/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 */
package psychopath;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.*;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArchiveFileSystemTest {
    @TempDir Path temp;

    @Test
    void sevenZipUrisIncludeTheSourceArchiveAndStillRoundTrip() throws Exception {
        for (String extension : new String[] {"7z", "rar"}) {
            Path source = Path.of("src/test/resources/root." + extension).toAbsolutePath().normalize();
            Directory root = Locator.file(source).asArchiveDirectory();
            try {
                var uri = root.file("root/1.txt").asURI();
                assertEquals("sevenzip", uri.getScheme(), extension);
                assertTrue(uri.toString().startsWith("sevenzip:" + source.toUri().toASCIIString() + "!/root/1.txt"),
                        extension + " " + uri);
                assertTrue(uri.getFragment().startsWith("mount="), extension);
                assertEquals("/root/1.txt", root.asJavaPath().getFileSystem().provider().getPath(uri).normalize().toString(), extension);
            } finally {
                root.asJavaPath().getFileSystem().close();
            }
        }

        Directory zip = Locator.file("src/test/resources/root.zip").asArchiveDirectory();
        try {
            var uri = zip.file("root/1.txt").asURI();
            assertEquals("jar", uri.getScheme());
            assertNull(uri.getQuery());
        } finally {
            zip.asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void archiveFormatsExposeSameRootContent() throws Exception {
        for (String extension : new String[] {"zip", "7z", "rar"}) {
            Directory root = Locator.file("src/test/resources/root." + extension).asArchiveDirectory();
            try {
                Directory contents = root.directory("root");
                File file = contents.file("1.txt");
                assertTrue(file.size() > 0, extension);
                byte[] bytes = file.bytes();
                assertEquals(file.text(), new String(bytes, java.nio.charset.StandardCharsets.UTF_8), extension);
                try (var stream = file.newInputStream()) {
                    assertArrayEquals(bytes, stream.readAllBytes(), extension);
                }
                assertTrue(contents.walkFile().toList().size() > 0, extension);
                assertTrue(contents.walkFile("*.txt").toList().size() > 0, extension);
                Path target = temp.resolve(extension + "-copy.txt");
                Files.copy(file.asJavaPath(), target, StandardCopyOption.COPY_ATTRIBUTES);
                assertArrayEquals(bytes, Files.readAllBytes(target), extension);
                assertEquals(Files.getLastModifiedTime(file.asJavaPath()), Files.getLastModifiedTime(target), extension);
            } finally {
                root.asJavaPath().getFileSystem().close();
            }
        }
    }

    @Test
    void moveFromReadOnlyRarFailsBeforeCreatingDestination() throws Exception {
        Directory mounted = Locator.file("src/test/resources/root.rar").asArchiveDirectory();
        Path destination = temp.resolve("must-not-exist");
        try {
            assertTrue(mounted.asJavaPath().getFileSystem().isReadOnly());
            assertThrows(java.nio.file.ReadOnlyFileSystemException.class,
                    () -> mounted.moveTo(Locator.directory(destination)));
            assertFalse(Files.exists(destination));
        } finally {
            mounted.asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void zipAndSevenZipViewsAreWritableAndSeekable() throws Exception {
        Path zipCopy = temp.resolve("writable.zip");
        Files.copy(Path.of("src/test/resources/root.zip"), zipCopy);
        Path sevenCopy = temp.resolve("writable.7z");
        Files.copy(Path.of("src/test/resources/root.7z"), sevenCopy);
        Directory zip = Locator.file(zipCopy).asArchiveDirectory();
        Directory seven = Locator.file(sevenCopy).asArchiveDirectory();
        try {
            assertEquals("jar", zip.asJavaPath().getFileSystem().provider().getScheme());
            assertFalse(zip.asJavaPath().getFileSystem().isReadOnly());
            Path added = zip.asJavaPath().resolve("new.txt");
            Files.writeString(added, "ok");
            assertEquals("ok", Files.readString(added));

            assertFalse(seven.asJavaPath().getFileSystem().isReadOnly());
            seven.file("new.txt").text("written");
            assertEquals("written", seven.file("new.txt").text());
            var path = seven.directory("root").file("1.txt").asJavaPath();
            try (SeekableByteChannel channel = Files.newByteChannel(path, StandardOpenOption.READ)) {
                ByteBuffer small = ByteBuffer.allocate(3);
                assertTrue(channel.read(small) > 0);
                channel.position(0);
                assertTrue(channel.read(small.clear()) > 0);
                channel.position(Long.MAX_VALUE);
                assertEquals(-1, channel.read(ByteBuffer.allocate(1)));
                assertEquals(Long.MAX_VALUE, channel.position());
            }
        } finally {
            zip.asJavaPath().getFileSystem().close();
            seven.asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void streamsAreIndependentAndClosingFilesystemInvalidatesPaths() throws Exception {
        Directory mounted = Locator.file("src/test/resources/root.7z").asArchiveDirectory();
        var path = mounted.directory("root").file("1.txt").asJavaPath();
        var first = Files.newInputStream(path);
        var second = Files.newInputStream(path);
        try {
            assertEquals(first.read(), second.read());
        } finally {
            first.close();
            second.close();
        }
        mounted.asJavaPath().getFileSystem().close();
        assertThrows(Exception.class, () -> Files.newInputStream(path));
    }

    @Test
    void listingAndReadingDoNotMaterializeArchiveEntries() throws Exception {
        Path cache = Path.of(System.getProperty("java.io.tmpdir"), "psychopath");
        java.util.Set<Path> before = snapshot(cache);
        var mounted = Locator.file("src/test/resources/root.7z").asArchiveDirectory();
        mounted.walkFile().toList().forEach(file -> file.bytes());
        try {
            assertEquals(before, snapshot(cache));
        } finally {
            mounted.asJavaPath().getFileSystem().close();
        }
    }

    private static java.util.Set<Path> snapshot(Path root) throws Exception {
        if (Files.notExists(root)) return java.util.Set.of();
        try (var paths = Files.walk(root)) {
            return paths.map(root::relativize).collect(java.util.stream.Collectors.toSet());
        }
    }

    @Test
    void changedArchiveSourceFailsOnRead() throws Exception {
        Path copy = temp.resolve("changing.7z");
        Files.copy(Path.of("src/test/resources/root.7z"), copy);
        Directory mounted = Locator.file(copy).asArchiveDirectory();
        var path = mounted.directory("root").file("1.txt").asJavaPath();
        try {
            Files.write(copy, new byte[] {1}, StandardOpenOption.APPEND);
            assertThrows(java.io.IOException.class, () -> Files.readAllBytes(path));
        } finally {
            mounted.asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void closingFilesystemWithOpenStreamTerminatesAndInvalidatesStream() throws Exception {
        Path archive = temp.resolve("large.7z");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("large.bin"));
            zip.write(new byte[1024 * 1024]);
            zip.closeEntry();
        }
        Directory mounted = Locator.file(archive).asArchiveDirectory();
        var path = mounted.file("large.bin").asJavaPath();
        var stream = Files.newInputStream(path);
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () -> {
            stream.read();
            mounted.asJavaPath().getFileSystem().close();
        });
        try (stream) {
            assertThrows(java.io.IOException.class, stream::read);
        }
    }

    @Test
    void unpackOptionsWorkAcrossArchiveFormats() throws Exception {
        for (String extension : new String[] {"zip", "7z", "rar"}) {
            Path outPath = temp.resolve(extension + "-out");
            Directory out = Locator.directory(outPath);
            out.file("selected/1.txt").text("preserve");
            File archive = Locator.file("src/test/resources/root." + extension);
            archive.unpackTo(out, option -> option.strip().allocateIn("selected").glob("root/*.txt").skipExisting());
            assertEquals("preserve", out.file("selected/1.txt").text());
            archive.unpackTo(out, option -> option.strip().allocateIn("selected").glob("root/*.txt").replaceExisting());
            assertNotEquals("preserve", out.file("selected/1.txt").text());
            assertFalse(out.file("selected/2.bin").isPresent());
        }
    }

    @Test
    void unpackEventsKeepSourceFilesReadableAfterCompletion() throws Exception {
        Directory destination = Locator.directory(temp.resolve("events"));
        File archive = Locator.file("src/test/resources/root.7z");
        java.util.List<File> events = archive.observeUnpackingTo(destination).toList();
        assertFalse(events.isEmpty());
        for (File source : events) {
            assertTrue(source.asJavaPath().getFileSystem().isOpen());
            assertTrue(source.bytes().length > 0);
        }
        events.get(0).asJavaPath().getFileSystem().close();
    }

    @Test
    void takingOneUnpackEventCopiesOnlyItsFile() throws Exception {
        Directory destination = Locator.directory(temp.resolve("one-event"));
        File archive = Locator.file("src/test/resources/root.7z");
        java.util.List<File> events = archive.observeUnpackingTo(destination).take(1).toList();
        assertEquals(1, events.size());
        try {
            assertTrue(events.get(0).asJavaPath().getFileSystem().isOpen());
            assertTrue(events.get(0).bytes().length > 0);
            assertEquals(1, destination.walkFile().toList().size());
        } finally {
            events.get(0).asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void skippedFilesStillProduceReadableUnpackEventsWithoutReplacement() throws Exception {
        for (String extension : new String[] {"zip", "7z", "rar"}) {
            Directory destination = Locator.directory(temp.resolve(extension + "-all-skipped"));
            for (int i = 1; i <= 3; i++) {
                destination.file("root/" + i + ".txt").text("keep-" + i);
            }
            File archive = Locator.file("src/test/resources/root." + extension);
            java.util.List<File> events = archive.observeUnpackingTo(destination,
                    option -> option.glob("root/*.txt").skipExisting()).toList();
            assertEquals(3, events.size(), extension);
            try {
                for (File source : events) {
                    assertTrue(source.bytes().length > 0, extension);
                }
                for (int i = 1; i <= 3; i++) {
                    assertEquals("keep-" + i, destination.file("root/" + i + ".txt").text(), extension);
                }
            } finally {
                events.stream().map(source -> source.asJavaPath().getFileSystem()).distinct()
                        .filter(java.nio.file.FileSystem::isOpen).forEach(fs -> {
                            try {
                                fs.close();
                            } catch (java.io.IOException e) {
                                throw new java.io.UncheckedIOException(e);
                            }
                        });
            }
        }
    }

    @Test
    void packToWritesRealSevenZipArchives() throws Exception {
        Directory source = Locator.directory(temp.resolve("pack-source"));
        source.file("1.txt").text("one");
        source.directory("sub").file("2.txt").text("two-two");

        File target = Locator.file(temp.resolve("packed.7z"));
        source.packTo(target);
        Directory root = target.asArchiveDirectory();
        try {
            assertEquals("sevenzip", root.asJavaPath().getFileSystem().provider().getScheme());
            assertEquals("one", root.file("pack-source/1.txt").text());
            assertEquals("two-two", root.file("pack-source/sub/2.txt").text());
        } finally {
            root.asJavaPath().getFileSystem().close();
        }

        File stripped = Locator.file(temp.resolve("stripped.7z"));
        source.packTo(stripped, option -> option.strip());
        Directory strippedRoot = stripped.asArchiveDirectory();
        try {
            assertEquals("one", strippedRoot.file("1.txt").text());
            assertEquals("two-two", strippedRoot.file("sub/2.txt").text());
        } finally {
            strippedRoot.asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void sevenZipEntriesCanBeCreatedUpdatedDeletedMovedAndRetimed() throws Exception {
        Path archive = temp.resolve("editable.7z");
        Files.copy(Path.of("src/test/resources/root.7z"), archive);
        Directory root = Locator.file(archive).asArchiveDirectory();
        try {
            assertFalse(root.asJavaPath().getFileSystem().isReadOnly());
            root.file("root/1.txt").text("CHANGED");
            assertEquals("CHANGED", root.file("root/1.txt").text());
            root.file("new.txt").text("CREATED");
            assertEquals("CREATED", root.file("new.txt").text());
            Files.createDirectory(root.asJavaPath().resolve("emptydir"));
            assertTrue(Files.isDirectory(root.asJavaPath().resolve("emptydir")));
            root.file("new.txt").delete();
            assertTrue(root.file("new.txt").isAbsent());
            root.file("root/2.txt").moveTo(root.directory("root"));
            assertTrue(root.file("root/2.txt").isPresent());
            Files.setLastModifiedTime(root.file("root/1.txt").asJavaPath(),
                    java.nio.file.attribute.FileTime.from(java.time.Instant.ofEpochMilli(1600000000000L)));
            assertEquals(1600000000000L, root.file("root/1.txt").lastModifiedMilli());
        } finally {
            root.asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void sevenZipWriteChannelsAndAppendMatchZipBehavior() throws Exception {
        Path archive = temp.resolve("channel.7z");
        Files.copy(Path.of("src/test/resources/root.7z"), archive);
        Directory root = Locator.file(archive).asArchiveDirectory();
        try {
            Path appended = root.asJavaPath().resolve("appended.txt");
            try (var out = Files.newOutputStream(appended, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                out.write('a');
            }
            try (var out = Files.newOutputStream(appended, StandardOpenOption.APPEND)) {
                out.write('b');
            }
            assertEquals("ab", Files.readString(appended));
            Path channelPath = root.asJavaPath().resolve("channel.txt");
            try (var channel = Files.newByteChannel(channelPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                channel.write(java.nio.ByteBuffer.wrap("xyz".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            }
            assertEquals("xyz", Files.readString(channelPath));
            try (var channel = java.nio.channels.FileChannel.open(channelPath, StandardOpenOption.WRITE)) {
                assertTrue(channel.isOpen());
            }
        } finally {
            root.asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void archiveUrlsAndExternalFormsWorkForBothFormats() throws Exception {
        for (String extension : new String[] {"zip", "7z"}) {
            Directory root = Locator.file("src/test/resources/root." + extension).asArchiveDirectory();
            try {
                File entry = root.file("root/1.txt");
                assertEquals("1", new String(entry.asURL().openStream().readAllBytes()));
                assertTrue(entry.externalForm().endsWith("!/root/1.txt") || entry.externalForm().contains("!/root/1.txt"));
            } finally {
                root.asJavaPath().getFileSystem().close();
            }
        }
    }
}
