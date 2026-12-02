/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *          https://opensource.org/licenses/MIT
 */
package psychopath;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

class ArchivePathTest {
    @TempDir Path temp;

    private ArchiveFileSystem fs() throws Exception {
        Path source = Files.createTempFile(temp, "archive", ".7z");
        BasicFileAttributes attrs = Files.readAttributes(source, BasicFileAttributes.class);
        var time = attrs.lastModifiedTime();
        return new ArchiveFileSystem(source, null, new Archiver7.Index(attrs, Map.of(
                "/", new ArchiveFileSystem.Entry("/", -1, true, 0, time, time, time),
                "/root", new ArchiveFileSystem.Entry("/root", -1, true, 0, time, time, time),
                "/root/file", new ArchiveFileSystem.Entry("/root/file", 0, false, 0, time, time, time)), null));
    }
    @Test void pathOperations() throws Exception {
        ArchiveFileSystem fs=fs();
        try {
            Path p=fs.getPath("/root/a/../file");
            assertEquals(fs, fs.provider().getFileSystem(p.toUri()));
            assertEquals("/root/file",p.normalize().toString());
            assertEquals("/",p.getRoot().toString());
            assertEquals("file",p.getFileName().toString());
            assertEquals("/root/a/..",p.getParent().toString());
            assertEquals("/root/file",fs.getPath("/root").resolve("file").toString());
            assertEquals("../other",fs.getPath("/root/file").relativize(fs.getPath("/root/other")).toString());
            assertTrue(fs.getPath("/root").startsWith(fs.getPath("/")));
            assertEquals(4,p.getNameCount());
            assertEquals("file",fs.getPath("folder/file").getFileName().toString());
            var matcher=fs.getPathMatcher("glob:{*.txt,*.md}");
            assertTrue(matcher.matches(fs.getPath("readme.md")));
            assertFalse(matcher.matches(fs.getPath("readme.bin")));
            assertTrue(fs.getPathMatcher("glob:[a-z].txt").matches(fs.getPath("x.txt")));
            assertTrue(fs.getPathMatcher("glob:[!0-9].txt").matches(fs.getPath("x.txt")));
            assertFalse(fs.getPathMatcher("glob:[!a].txt").matches(fs.getPath("a.txt")));
            assertTrue(fs.getPathMatcher("glob:{*.txt,*.md}").matches(fs.getPath("readme.txt")));
            assertEquals(3, fs.getPath("a/../b").getNameCount());
            assertEquals("..", fs.getPath("a/../b").getName(1).toString());
            var store=fs.provider().getFileStore(fs.getPath("/"));
            assertTrue(store.isReadOnly());
            assertTrue(store.supportsFileAttributeView("basic"));
            assertEquals(Map.of("size", 0L), fs.provider().readAttributes(fs.getPath("/"), "basic:size"));
            assertThrows(IllegalArgumentException.class,
                    () -> fs.provider().readAttributes(fs.getPath("/"), "basic"));
        } finally { fs.close(); }
    }
    @Test void pathsAreMountSpecific() throws Exception {
        ArchiveFileSystem a=fs(), b=fs();
        try {
            assertNotEquals(a.getPath("/x"),b.getPath("/x"));
            assertThrows(java.nio.file.ProviderMismatchException.class,()->a.getPath("/x").resolve(b.getPath("/y")));
        } finally { a.close(); b.close(); }
    }

    @Test void closingMountUnregistersUri() throws Exception {
        ArchiveFileSystem fs = fs();
        var uri = fs.getPath("/root/file").toUri();
        assertEquals(fs, fs.provider().getFileSystem(uri));
        fs.close();
        assertThrows(java.nio.file.FileSystemNotFoundException.class,
                () -> fs.provider().getFileSystem(uri));
    }
}
