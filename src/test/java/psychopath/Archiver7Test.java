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

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.zip.CRC32;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.sf.sevenzipjbinding.SevenZipException;

class Archiver7Test {

    @TempDir
    Path temp;

    @Test
    void safeEntryPaths() throws Exception {
        var root = temp;
        for (String unsafe : new String[] {"../escape", "a/../../escape", "/absolute", "\\\\server\\share", "C:\\escape",
                "file:stream", ".", "folder/../file", "CON.txt", "folder./file"}) {
            assertThrows(IOException.class, () -> Archiver7.safePath(root, unsafe), unsafe);
        }
        var valid = Archiver7.safePath(root, "folder\\sub/file.txt");
        org.junit.jupiter.api.Assertions.assertTrue(valid.startsWith(root));
    }

    @Test
    void successfulExtractionCanBeOpenedRepeatedly() {
        File archive = Locator.file("src/test/resources/root.7z");
        var first = archive.asArchiveDirectory();
        var second = archive.asArchiveDirectory();
        org.junit.jupiter.api.Assertions.assertTrue(first.directory("root").file("1.txt").isPresent());
        org.junit.jupiter.api.Assertions.assertTrue(second.directory("root").file("1.txt").isPresent());
    }

    @Test
    void corruptArchiveFailureIsNotCached() throws Exception {
        Path corrupt = temp.resolve("broken.7z");
        Files.write(corrupt, new byte[] {0, 1, 2, 3});
        File archive = Locator.file(corrupt);
        assertThrows(SevenZipException.class, archive::asArchiveDirectory);
        assertThrows(SevenZipException.class, archive::asArchiveDirectory);
    }

    @Test
    void traversalEntryIsRejectedAtMountWithoutEscaping() throws Exception {
        Path archivePath = temp.resolve("unsafe.7z");
        String escapedName = "escaped-" + java.util.UUID.randomUUID() + ".txt";
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archivePath))) {
            zip.putNextEntry(new ZipEntry("../" + escapedName));
            zip.write("escape".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        assertThrows(IOException.class, () -> Locator.file(archivePath).asArchiveDirectory());
        org.junit.jupiter.api.Assertions.assertFalse(Files.exists(temp.resolve(escapedName)));
    }

    @Test
    void lateCrcFailureIsLazyAndDoesNotPoisonSubsequentMount() throws Exception {
        Path archivePath = temp.resolve("late-failure.7z");
        byte[] payload = "stored-payload-for-crc".getBytes(StandardCharsets.UTF_8);
        byte[] valid = storedZip(payload);
        byte[] damaged = valid.clone();
        int payloadOffset = find(damaged, payload);
        org.junit.jupiter.api.Assertions.assertTrue(payloadOffset > 0);
        damaged[payloadOffset] ^= 0x40;
        Files.write(archivePath, damaged);
        var originalModified = Files.getLastModifiedTime(archivePath);
        var damagedMount = Locator.file(archivePath).asArchiveDirectory();
        org.junit.jupiter.api.Assertions.assertTrue(damagedMount.file("payload.bin").isPresent());
        assertThrows(IOException.class, () -> Files.readAllBytes(damagedMount.file("payload.bin").asJavaPath()));
        damagedMount.asJavaPath().getFileSystem().close();

        Files.write(archivePath, valid);
        Files.setLastModifiedTime(archivePath, originalModified);
        org.junit.jupiter.api.Assertions.assertEquals(valid.length, Files.size(archivePath));
        var extracted = Locator.file(archivePath).asArchiveDirectory();
        org.junit.jupiter.api.Assertions.assertArrayEquals(payload, extracted.file("payload.bin").bytes());
        extracted.asJavaPath().getFileSystem().close();
    }

    @Test
    void symbolicLinkTarEntryIsRejectedAtMount() throws Exception {
        Path archivePath = temp.resolve("link.7z");
        String escapeName = "escaped-link-" + java.util.UUID.randomUUID();
        Files.write(archivePath, tarWithSymlink("link", "../" + escapeName));
        assertThrows(IOException.class, () -> Locator.file(archivePath).asArchiveDirectory());
        org.junit.jupiter.api.Assertions.assertFalse(Files.exists(temp.resolve(escapeName)));
    }

    private static byte[] storedZip(byte[] content) throws Exception {
        CRC32 crc = new CRC32();
        crc.update(content);
        Path tempZip = Files.createTempFile("archiver7-crc-", ".zip");
        try {
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(tempZip))) {
                ZipEntry entry = new ZipEntry("payload.bin");
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(content.length);
                entry.setCompressedSize(content.length);
                entry.setCrc(crc.getValue());
                zip.putNextEntry(entry);
                zip.write(content);
                zip.closeEntry();
            }
            return Files.readAllBytes(tempZip);
        } finally {
            Files.deleteIfExists(tempZip);
        }
    }

    private static int find(byte[] data, byte[] sequence) {
        outer: for (int i = 0; i <= data.length - sequence.length; i++) {
            for (int j = 0; j < sequence.length; j++) if (data[i + j] != sequence[j]) continue outer;
            return i;
        }
        return -1;
    }

    private static byte[] tarWithSymlink(String name, String target) {
        byte[] tar = new byte[1536];
        byte[] header = Arrays.copyOf(tar, 512);
        put(header, 0, 100, name);
        put(header, 100, 8, "0000777");
        put(header, 108, 8, "0000000");
        put(header, 116, 8, "0000000");
        put(header, 124, 12, "00000000000");
        put(header, 136, 12, "00000000000");
        Arrays.fill(header, 148, 156, (byte) ' ');
        header[156] = '2';
        put(header, 157, 100, target);
        put(header, 257, 6, "ustar");
        header[262] = 0;
        put(header, 263, 2, "00");
        long checksum = 0;
        for (byte value : header) checksum += value & 0xff;
        put(header, 148, 8, String.format("%06o", checksum) + "\0 ");
        System.arraycopy(header, 0, tar, 0, header.length);
        return tar;
    }

    private static void put(byte[] target, int offset, int width, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, target, offset, Math.min(width, bytes.length));
    }
}
