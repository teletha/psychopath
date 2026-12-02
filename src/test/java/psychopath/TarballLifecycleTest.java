/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 */
package psychopath;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TarballLifecycleTest {
    @TempDir Path temp;

    private static final List<String> SUFFIXES = List.of(
            ".tar", ".tar.gz", ".tgz", ".tar.bz2", ".tbz", ".tbz2", ".tar.xz", ".txz");

    @Test
    void updateOperationsSurviveCloseAndReopenAcrossTarCodecs() throws Exception {
        Path source = temp.resolve("seed");
        Files.createDirectories(source.resolve("nested"));
        Files.writeString(source.resolve("keep.txt"), "preserve");
        Files.writeString(source.resolve("delete.txt"), "remove");
        Files.writeString(source.resolve("nested/old.txt"), "old");
        FileTime time = FileTime.from(Instant.parse("2020-09-13T12:26:40Z"));

        for (String suffix : SUFFIXES) {
            Path archive = temp.resolve("lifecycle" + suffix);
            Locator.directory(source).packTo(Locator.file(archive));
            Directory mount = Locator.file(archive).asArchiveDirectory();
            Path root = mount.asJavaPath();
            try {
                Path old = root.resolve("seed/nested/old.txt");
                Path moved = root.resolve("seed/nested/renamed.txt");
                Files.move(old, moved, StandardCopyOption.ATOMIC_MOVE);
                Path created = root.resolve("seed/new.txt");
                Files.writeString(created, "created", StandardOpenOption.CREATE_NEW);
                Files.createDirectory(root.resolve("seed/empty"));
                assertThrows(java.nio.file.FileAlreadyExistsException.class,
                        () -> Files.createDirectory(root.resolve("seed/empty")), suffix);
                Files.setLastModifiedTime(moved, time);
                Files.delete(root.resolve("seed/delete.txt"));
                assertThrows(java.nio.file.NoSuchFileException.class,
                        () -> Files.readAttributes(old, BasicFileAttributes.class), suffix);
                assertEquals(time, Files.getLastModifiedTime(moved), suffix);
                assertEquals("created", Files.readString(created), suffix);
            } finally {
                root.getFileSystem().close();
            }

            Directory reopened = Locator.file(archive).asArchiveDirectory();
            try {
                Path path = reopened.asJavaPath();
                assertEquals("preserve", Files.readString(path.resolve("seed/keep.txt")), suffix);
                assertFalse(Files.exists(path.resolve("seed/delete.txt")), suffix);
                assertEquals("old", Files.readString(path.resolve("seed/nested/renamed.txt")), suffix);
                assertEquals("created", Files.readString(path.resolve("seed/new.txt")), suffix);
                assertTrue(Files.isDirectory(path.resolve("seed/empty")), suffix);
                assertEquals(time, Files.getLastModifiedTime(path.resolve("seed/nested/renamed.txt")), suffix);
            } finally {
                reopened.asJavaPath().getFileSystem().close();
            }
        }
    }

    @Test
    void compressedMountBackingTarIsRemovedOnCloseAndRefresh() throws Exception {
        Path source = temp.resolve("source");
        Files.createDirectories(source);
        Files.writeString(source.resolve("one.txt"), "one");
        Path archive = temp.resolve("backing.tar.gz");
        Locator.directory(source).packTo(Locator.file(archive));

        Path secondBacking;
        Directory mount = Locator.file(archive).asArchiveDirectory();
        try (ArchiveFileSystem fs = (ArchiveFileSystem) mount.asJavaPath().getFileSystem()) {
            Path firstBacking = fs.content();
            assertNotEquals(archive, firstBacking);
            assertTrue(Files.exists(firstBacking));
            Files.writeString(mount.asJavaPath().resolve("source/two.txt"), "two");
            secondBacking = fs.content();
            assertNotEquals(firstBacking, secondBacking);
            assertFalse(Files.exists(firstBacking));
            assertTrue(Files.exists(secondBacking));
        }
        assertFalse(Files.exists(secondBacking));
    }
}
