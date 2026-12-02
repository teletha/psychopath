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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TarballTest {
    @TempDir
    Path temp;

    private static final String[] SUFFIXES = {
            ".tar", ".tar.gz", ".tgz", ".tar.bz2", ".tbz", ".tbz2", ".tar.xz", ".txz"
    };

    @Test
    void packsAndMountsEveryTarCompressionSuffix() throws Exception {
        Directory source = Locator.directory(temp.resolve("source"));
        source.file("one.txt").text("one");
        source.directory("nested").file("two.txt").text("two");

        for (String suffix : SUFFIXES) {
            File archive = Locator.file(temp.resolve("packed" + suffix));
            source.packTo(archive);
            Directory mounted = archive.asArchiveDirectory();
            try {
                assertFalse(mounted.asJavaPath().getFileSystem().isReadOnly(), suffix);
                assertEquals("one", mounted.file("source/one.txt").text(), suffix);
                assertEquals("two", mounted.file("source/nested/two.txt").text(), suffix);
                assertEquals(archive.asJavaPath(), mounted.upper().asJavaPath(), suffix);
                mounted.file("added.txt").text("added");
            } finally {
                mounted.asJavaPath().getFileSystem().close();
            }

            Directory reopened = archive.asArchiveDirectory();
            try {
                assertEquals("added", reopened.file("added.txt").text(), suffix);
                assertEquals("one", reopened.file("source/one.txt").text(), suffix);
            } finally {
                reopened.asJavaPath().getFileSystem().close();
            }

            Directory out = Locator.directory(temp.resolve("out" + suffix.replace('.', '_')));
            archive.unpackTo(out);
            assertEquals("one", out.file("source/one.txt").text(), suffix);
            assertEquals("added", out.file("added.txt").text(), suffix);
        }
    }

    @Test
    void updatesPreserveUnchangedEntriesForTarball() throws Exception {
        Directory source = Locator.directory(temp.resolve("update-source"));
        source.file("keep.txt").text("unchanged");
        source.file("replace.txt").text("old");
        for (String suffix : new String[] {".tar.gz", ".tgz", ".tar.bz2", ".tbz", ".tbz2", ".tar.xz", ".txz",
                }) {
            File archive = Locator.file(temp.resolve("update" + suffix));
            source.packTo(archive);
            Directory mounted = archive.asArchiveDirectory();
            try {
                mounted.file("update-source/replace.txt").text("new");
                Files.writeString(mounted.file("update-source/replace.txt").asJavaPath(), "+append",
                        java.nio.file.StandardOpenOption.APPEND);
            } finally {
                mounted.asJavaPath().getFileSystem().close();
            }
            Directory reopened = archive.asArchiveDirectory();
            try {
                assertEquals("unchanged", reopened.file("update-source/keep.txt").text(), suffix);
                assertEquals("new+append", reopened.file("update-source/replace.txt").text(), suffix);
                byte[] bytes = Files.readAllBytes(archive.asJavaPath());
                assertTrue(bytes.length > 4, suffix);
                assertCompressionMagic(bytes, suffix);
            } finally {
                reopened.asJavaPath().getFileSystem().close();
            }
        }
    }

    @Test
    void conventionalGzipTarWithDotRootAndEmptyDirectoryIsReadable() throws Exception {
        Path archive = temp.resolve("standard.tar.gz");
        byte[] tar = tar(
                entry("./", new byte[0], true),
                entry("./child/file.txt", "fixture".getBytes(StandardCharsets.UTF_8), false),
                entry("./empty/", new byte[0], true));
        try (GZIPOutputStream gzip = new GZIPOutputStream(Files.newOutputStream(archive))) {
            gzip.write(tar);
        }
        Directory mounted = Locator.file(archive).asArchiveDirectory();
        try {
            assertEquals("fixture", mounted.file("child/file.txt").text());
            assertTrue(mounted.directory("empty").isPresent());
        } finally {
            mounted.asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void standaloneCompressorsRemainOrdinaryBytePreservingFiles() throws Exception {
        Directory source = Locator.directory(temp.resolve("compressor-source"));
        source.file("payload.txt").text("real compressed TAR payload");
        String[] tarSuffixes = {".tar.gz", ".tar.bz2", ".tar.xz"};
        String[] suffixes = {".gz", ".bz2", ".xz"};
        for (int i = 0; i < suffixes.length; i++) {
            Path tarPath = temp.resolve("standalone-source" + tarSuffixes[i]);
            source.packTo(Locator.file(tarPath));
            byte[] content = Files.readAllBytes(tarPath);
            assertCompressionMagic(content, tarSuffixes[i]);
            String suffix = suffixes[i];
            Path original = temp.resolve("data" + suffix);
            Files.write(original, content);
            File file = Locator.file(original);
            assertThrows(java.nio.file.FileSystemNotFoundException.class, file::asArchiveDirectory, suffix);
            Path copy = temp.resolve("copy" + suffix);
            file.copyTo(Locator.file(copy));
            assertArrayEquals(content, Files.readAllBytes(copy), suffix);
            Path moved = temp.resolve("moved" + suffix);
            Locator.file(copy).moveTo(Locator.file(moved));
            assertArrayEquals(content, Files.readAllBytes(moved), suffix);
        }
    }

    private static void assertCompressionMagic(byte[] bytes, String suffix) {
        switch (suffix) {
        case ".tar.gz", ".tgz":
            assertEquals(0x1f, bytes[0] & 0xff, suffix);
            assertEquals(0x8b, bytes[1] & 0xff, suffix);
            break;
        case ".tar.bz2", ".tbz", ".tbz2":
            assertEquals('B', bytes[0], suffix);
            assertEquals('Z', bytes[1], suffix);
            assertEquals('h', bytes[2], suffix);
            break;
        case ".tar.xz", ".txz":
            assertArrayEquals(new byte[] {(byte) 0xfd, '7', 'z', 'X', 'Z', 0}, Arrays.copyOf(bytes, 6), suffix);
            break;
        default:
            break;
        }
    }

    @Test
    void rawGzipStreamNamedAsTarGzIsNotAnArchiveOfFlatData() throws Exception {
        Path path = temp.resolve("malformed.tar.gz");
        try (GZIPOutputStream gzip = new GZIPOutputStream(Files.newOutputStream(path))) {
            gzip.write("not a tar".getBytes(StandardCharsets.UTF_8));
        }
        assertThrows(Exception.class, () -> Locator.file(path).asArchiveDirectory());
    }

    private static byte[] entry(String name, byte[] data, boolean directory) throws IOException {
        byte[] header = new byte[512];
        put(header, 0, 100, name);
        put(header, 100, 8, directory ? "0000755\0" : "0000644\0");
        put(header, 108, 8, "0000000\0");
        put(header, 116, 8, "0000000\0");
        put(header, 124, 12, octal(data.length, 11));
        put(header, 136, 12, "00000000000");
        Arrays.fill(header, 148, 156, (byte) ' ');
        header[156] = (byte) (directory ? '5' : '0');
        put(header, 257, 6, "ustar\0");
        put(header, 263, 2, "00");
        long checksum = 0;
        for (byte value : header) checksum += value & 0xff;
        put(header, 148, 8, String.format("%06o", checksum) + "\0 ");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(header);
        out.write(data);
        if (data.length % 512 != 0) out.write(new byte[512 - data.length % 512]);
        return out.toByteArray();
    }

    private static byte[] tar(byte[]... entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] entry : entries) out.write(entry);
        out.write(new byte[1024]);
        return out.toByteArray();
    }

    private static String octal(int value, int width) {
        return String.format("%0" + width + "o", value);
    }

    private static void put(byte[] target, int offset, int length, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, target, offset, Math.min(length, bytes.length));
    }
}
