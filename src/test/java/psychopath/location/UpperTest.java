/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *          https://opensource.org/licenses/MIT
 */
package psychopath.location;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import psychopath.Directory;
import psychopath.File;
import psychopath.Location;
import psychopath.Locator;

class UpperTest {
    @TempDir
    Path temp;

    @Test
    void lexicalUpperAndRoot() {
        Location<?> file = Locator.file(temp.resolve("missing").resolve("child.txt"));
        assertEquals(temp.resolve("missing"), file.upper().asJavaPath());
        assertEquals(temp, file.upper().upper().asJavaPath());
        assertNull(Locator.directory(temp.getRoot()).upper());
        assertNull(Locator.file(Path.of("single")).upper());
        assertInstanceOf(Directory.class, file.parent());
    }

    @Test
    void upperCrossesZipBoundaryToOriginalSource() throws Exception {
        Path archive = temp.resolve("space 日本 !.zip");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(archive))) {
            out.putNextEntry(new ZipEntry("folder/entry.txt"));
            out.write(1);
            out.closeEntry();
        }
        File source = Locator.file(archive);
        Directory mounted = source.asArchiveDirectory();
        try {
            Location<?> entry = mounted.file("folder/entry.txt");
            assertEquals("/folder", entry.upper().path());
            Location<?> archiveFile = entry.upper().upper().upper();
            assertEquals(source, archiveFile);
            assertEquals(source.parent(), archiveFile.upper());
            assertNotNull(entry.parent());
            assertNull(mounted.asJavaPath().getParent());
        } finally {
            mounted.asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void externalJarFilesystemRootCanRecoverItsSource() throws Exception {
        Path archive = temp.resolve("external.jar");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(archive))) {
            out.putNextEntry(new ZipEntry("entry"));
            out.closeEntry();
        }
        try (var fs = java.nio.file.FileSystems.newFileSystem(archive, Map.of())) {
            assertEquals(archive.toAbsolutePath(), Locator.directory(fs.getPath("/")).upper().asJavaPath());
            assertNull(Locator.file(fs.getPath("entry")).upper());
        }
    }

    @Test
    void allMountedArchiveFormatsRetainTheirOriginalSource() throws Exception {
        for (String extension : new String[] {"zip", "jar", "7z", "rar"}) {
            Path original = Path.of("src/test/resources/root." + extension);
            Path archivePath = temp.resolve("copy." + extension);
            Files.copy(extension.equals("jar") ? Path.of("src/test/resources/root.zip") : original, archivePath);
            File archive = Locator.file(archivePath);
            Directory root = archive.asArchiveDirectory();
            try {
                Path rootPath = root.asJavaPath();
                Location<?> reconstructedRoot = Locator.directory(rootPath);
                assertNull(rootPath.getParent(), extension);
                assertInstanceOf(Directory.class, Locator.file(rootPath.resolve("root/1.txt")).parent());
                assertEquals(archive, reconstructedRoot.upper(), extension);
                assertEquals(archive.parent(), reconstructedRoot.upper().upper(), extension);
                assertEquals(archive, Locator.file(rootPath.resolve("root/1.txt")).upper().upper().upper(), extension);
                rootPath.getFileSystem().close();
                assertEquals(archive, reconstructedRoot.upper(), extension);
            } finally {
                if (root.asJavaPath().getFileSystem().isOpen()) root.asJavaPath().getFileSystem().close();
            }
        }
    }

    @Test
    void relativeArchiveSourceRepresentationIsPreserved() throws Exception {
        for (String extension : new String[] {"zip", "7z", "rar"}) {
            File source = Locator.file(Path.of("src/test/resources/root." + extension));
            Directory root = source.asArchiveDirectory();
            try {
                assertEquals(source, root.upper(), extension);
                assertEquals(source.parent(), root.upper().upper(), extension);
            } finally {
                root.asJavaPath().getFileSystem().close();
            }
        }
    }

    @Test
    void nestedArchiveOriginsCanBeTraversedWithoutExtraction() throws Exception {
        Path inner = Path.of("src/test/resources/root.7z");
        Path outerPath = temp.resolve("outer.zip");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(outerPath))) {
            out.putNextEntry(new ZipEntry("nested/inner.7z"));
            Files.copy(inner, out);
            out.closeEntry();
        }

        File outer = Locator.file(outerPath);
        Directory outerRoot = outer.asArchiveDirectory();
        Path innerPath = outerRoot.asJavaPath().resolve("nested/inner.7z");
        File innerArchive = Locator.file(innerPath);
        Directory innerRoot = innerArchive.asArchiveDirectory();
        try {
            Location<?> entry = innerRoot.file("root/1.txt");
            assertEquals(innerArchive, entry.upper().upper().upper());
            assertEquals(outerRoot.directory("nested").file("inner.7z"), entry.upper().upper().upper());
            assertEquals(outer, entry.upper().upper().upper().upper().upper().upper());
        } finally {
            innerRoot.asJavaPath().getFileSystem().close();
            outerRoot.asJavaPath().getFileSystem().close();
        }
    }
}
