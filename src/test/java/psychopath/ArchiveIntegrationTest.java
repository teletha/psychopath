/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 */
package psychopath;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.ClosedFileSystemException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArchiveIntegrationTest {
    @TempDir
    Path temp;

    @Test
    void emptyZipAndJarMountAndUnpackWithoutCreatingFiles() throws Exception {
        for (String suffix : List.of(".zip", ".jar")) {
            Path path = temp.resolve("empty" + suffix);
            try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
                zip.finish();
            }
            File archive = Locator.file(path);
            Directory root = archive.asArchiveDirectory();
            try (var filesystem = root.asJavaPath().getFileSystem()) {
                assertTrue(root.walkFile().toList().isEmpty(), suffix);
            }
            Directory output = Locator.directory(temp.resolve("empty-out-" + suffix.substring(1)));
            assertTrue(archive.observeUnpackingTo(output).toList().isEmpty(), suffix);
            assertTrue(output.walkFile().toList().isEmpty(), suffix);
        }
    }

    @Test
    void jarManifestIsReadableAndSelectedUnpackingDoesNotCopyOtherEntries() throws Exception {
        Path path = temp.resolve("application.jar");
        var manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Main-Class", "example.Application");
        try (var jar = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            jar.putNextEntry(new ZipEntry("resources/empty/"));
            jar.closeEntry();
            jar.putNextEntry(new ZipEntry("resources/payload.bin"));
            jar.write(new byte[] {1, 2, 3});
            jar.closeEntry();
        }
        File archive = Locator.file(path);
        Directory root = archive.asArchiveDirectory();
        try (var filesystem = root.asJavaPath().getFileSystem()) {
            assertTrue(root.directory("resources/empty").isPresent());
            try (var stream = root.file("META-INF/MANIFEST.MF").newInputStream()) {
                assertEquals("example.Application", new Manifest(stream).getMainAttributes().getValue("Main-Class"));
            }
        }
        Directory output = Locator.directory(temp.resolve("manifest-out"));
        var entries = archive.observeUnpackingTo(output, option -> option.glob("META-INF/*.MF").strip().allocateIn("meta")).toList();
        try {
            assertEquals(1, entries.size());
            assertEquals("MANIFEST.MF", entries.getFirst().name());
            try (var stream = output.file("meta/MANIFEST.MF").newInputStream()) {
                assertEquals("example.Application", new Manifest(stream).getMainAttributes().getValue("Main-Class"));
            }
            assertFalse(output.directory("resources").isPresent());
        } finally {
            if (!entries.isEmpty()) entries.getFirst().asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void nestedTarballResolvesItsOwnUriAndReadsThroughTheOuterMount() throws Exception {
        String entryName = "資料 #%.txt";
        File data = Locator.file(temp.resolve(entryName)).text("nested content");
        File inner = data.packTo(Locator.file(temp.resolve("inner #%.tar.gz")));

        for (String suffix : List.of(".zip", ".7z")) {
            File outer = inner.packTo(Locator.file(temp.resolve("outer #%" + suffix)));
            Directory outerView = outer.asArchiveDirectory();
            try (var outerFs = outerView.asJavaPath().getFileSystem()) {
                File nested = outerView.file(inner.name());
                Directory innerView = nested.asArchiveDirectory();
                try (var innerFs = innerView.asJavaPath().getFileSystem()) {
                    File entry = innerView.file(entryName);
                    assertEquals(nested, innerView.upper(), suffix);
                    assertEquals(entry.asJavaPath(), innerFs.provider().getPath(entry.asURI()), suffix);
                    try (var stream = entry.asURL().openStream()) {
                        assertArrayEquals(data.bytes(), stream.readAllBytes(), suffix);
                    }
                    Directory destination = Locator.directory(temp.resolve("nested-out-" + suffix.substring(1)));
                    var events = nested.observeUnpackingTo(destination).toList();
                    assertEquals(1, events.size(), suffix);
                    try (var extractionFs = events.getFirst().asJavaPath().getFileSystem()) {
                        assertArrayEquals(data.bytes(), destination.file(entryName).bytes(), suffix);
                    }
                    outerFs.close();
                    assertThrows(ClosedFileSystemException.class, () -> Files.newInputStream(entry.asJavaPath()), suffix);
                }
            }
        }
    }

    @Test
    void unpackCombinesDepthAndMetadataFilterAndHandlesZeroByteEntries() throws Exception {
        Directory source = Locator.directory(temp.resolve("source"));
        source.file("empty.txt").create();
        source.file("nonempty.txt").text("exclude by size");
        source.directory("deep").file("empty.txt").create();
        File archive = source.packTo(Locator.file(temp.resolve("filtered.tar.gz")), Option::strip);
        Directory output = Locator.directory(temp.resolve("filtered-out"));

        var events = archive.observeUnpackingTo(output,
                option -> option.depth(1).take((path, attrs) -> attrs.isDirectory() || attrs.size() == 0)).toList();
        assertEquals(List.of("empty.txt"), events.stream().map(File::name).toList());
        try (var filesystem = events.getFirst().asJavaPath().getFileSystem()) {
            assertEquals(0, Files.size(output.file("empty.txt").asJavaPath()));
            assertFalse(output.file("nonempty.txt").isPresent());
            assertFalse(output.file("deep/empty.txt").isPresent());
        }
    }

    @Test
    void stopExistingReportsTheConflictWithoutReplacingTheDestination() throws Exception {
        File source = Locator.file(temp.resolve("item.txt")).text("archive");
        File archive = source.packTo(Locator.file(temp.resolve("conflict.tar.xz")));
        Directory output = Locator.directory(temp.resolve("conflict-out"));
        output.file("item.txt").text("existing");

        assertThrows(FileAlreadyExistsException.class,
                () -> archive.observeUnpackingTo(output, Option::stopExisting).toList());
        assertEquals("existing", output.file("item.txt").text());
    }

    @Test
    void syncRemovesOnlyUnmatchedDestinationFilesWithinTheSelectedGlob() throws Exception {
        File source = Locator.file(temp.resolve("keep.txt")).text("fresh");
        File archive = source.packTo(Locator.file(temp.resolve("sync.tar.bz2")));
        Directory output = Locator.directory(temp.resolve("sync-out"));
        output.file("keep.txt").text("old");
        output.file("obsolete.txt").text("remove");
        output.file("unrelated.bin").text("preserve");

        var events = archive.observeUnpackingTo(output, option -> option.glob("*.txt").sync()).toList();
        assertEquals(1, events.size());
        try (var filesystem = events.getFirst().asJavaPath().getFileSystem()) {
            assertEquals("fresh", output.file("keep.txt").text());
            assertFalse(output.file("obsolete.txt").isPresent());
            assertEquals("preserve", output.file("unrelated.bin").text());
        }
    }

    @Test
    void replaceOldComparesArchiveEntryTimeRatherThanArchiveFileTime() throws Exception {
        File source = Locator.file(temp.resolve("entry.txt")).text("archive");
        FileTime archivedTime = FileTime.from(Instant.parse("2020-01-01T00:00:00Z"));
        Files.setLastModifiedTime(source.asJavaPath(), archivedTime);
        File archive = source.packTo(Locator.file(temp.resolve("mtime.7z")));
        Directory output = Locator.directory(temp.resolve("mtime-out"));
        File destination = output.file("entry.txt").text("newer than the entry");
        Files.setLastModifiedTime(destination.asJavaPath(), FileTime.from(Instant.parse("2021-01-01T00:00:00Z")));

        var skipped = archive.observeUnpackingTo(output, Option::replaceOld).toList();
        assertEquals(1, skipped.size());
        try (var filesystem = skipped.getFirst().asJavaPath().getFileSystem()) {
            assertEquals("newer than the entry", destination.text());
        }

        Files.setLastModifiedTime(destination.asJavaPath(), FileTime.from(Instant.parse("2019-01-01T00:00:00Z")));
        var copied = archive.observeUnpackingTo(output, Option::replaceOld).toList();
        assertEquals(1, copied.size());
        try (var filesystem = copied.getFirst().asJavaPath().getFileSystem()) {
            assertEquals("archive", destination.text());
            assertEquals(archivedTime, Files.getLastModifiedTime(destination.asJavaPath()));
        }
    }
}
