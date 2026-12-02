/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 */
package psychopath;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LegacyArchiveTest {
    private static final String NAME = "日本語.txt";
    private static final String LZH_NAME = "資料/ソ.txt";
    private static final byte[] CONTENT = "legacy archive payload\n".getBytes(StandardCharsets.US_ASCII);

    @TempDir
    Path temp;

    @Test
    void cabUtf8NameAndReadOnlyMount() throws Exception {
        check("cab", cab());
    }

    @Test
    void cpioUtf8NameAndReadOnlyMount() throws Exception {
        check("cpio", cpio());
    }

    @Test
    void lzhCp932NameAndLhaAliasAndReadOnlyMount() throws Exception {
        byte[] fixture = lzh();
        check("lzh", fixture, NAME);
        check("lha", fixture, NAME);
        check("level1.lzh", lzhWithExtensions(1), LZH_NAME);
        check("level2.lzh", lzhWithExtensions(2), LZH_NAME);
    }

    private void check(String extension, byte[] fixture) throws Exception {
        check(extension, fixture, NAME);
    }

    private void check(String extension, byte[] fixture, String name) throws Exception {
        Path archivePath = temp.resolve("archive." + extension);
        Files.write(archivePath, fixture);
        File archive = Locator.file(archivePath);
        Directory mounted = archive.asArchiveDirectory();
        try {
            assertTrue(mounted.walkFile().map(file -> mounted.asJavaPath().relativize(file.asJavaPath()).toString())
                    .toList().contains(name), extension);
            File entry = mounted.file(name);
            assertTrue(entry.isPresent(), extension);
            assertArrayEquals(CONTENT, entry.bytes(), extension);
            assertTrue(mounted.asJavaPath().getFileSystem().isReadOnly(), extension);
            try (SeekableByteChannel channel = Files.newByteChannel(entry.asJavaPath(), StandardOpenOption.READ)) {
                channel.position(CONTENT.length - 1);
                ByteBuffer lastByte = ByteBuffer.allocate(1);
                assertEquals(1, channel.read(lastByte), extension);
                assertEquals(CONTENT[CONTENT.length - 1], lastByte.array()[0], extension);
                assertEquals(-1, channel.read(ByteBuffer.allocate(1)), extension);
            }
            assertThrows(java.nio.file.ReadOnlyFileSystemException.class,
                    () -> Files.delete(entry.asJavaPath()), extension);
            assertThrows(java.nio.file.ReadOnlyFileSystemException.class,
                    () -> mounted.file("new.txt").text("no"), extension);

            Directory absentOutput = Locator.directory(temp.resolve(extension + "-absent"));
            assertTrue(archive.observeUnpackingTo(absentOutput, "**/no-such-entry-*").toList().isEmpty(), extension);
            assertTrue(absentOutput.walkFile().toList().isEmpty(), extension);
            Directory output = Locator.directory(temp.resolve(extension + "-out"));
            archive.unpackTo(output);
            assertArrayEquals(CONTENT, output.file(name).bytes(), extension);
        } finally {
            mounted.asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void wrongSuffixAndTruncatedCabAreRejectedAndValidArchiveCanBeReopened() throws Exception {
        Path wrongSuffixPath = temp.resolve("archive.lzh");
        Files.write(wrongSuffixPath, cab());
        assertThrows(IOException.class, () -> Locator.file(wrongSuffixPath).asArchiveDirectory());

        Path path = temp.resolve("archive.cab");
        byte[] validFixture = cab();
        Files.write(path, Arrays.copyOf(validFixture, 24));
        File archive = Locator.file(path);
        assertThrows(IOException.class, archive::asArchiveDirectory);

        Files.write(path, validFixture);
        Directory mounted = archive.asArchiveDirectory();
        try {
            assertArrayEquals(CONTENT, mounted.file(NAME).bytes());
        } finally {
            mounted.asJavaPath().getFileSystem().close();
        }
    }

    @Test
    void cpioHardLinkEntryIsRejectedWithoutExposingLinkedFile() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        cpioEntry(out, "file.txt".getBytes(StandardCharsets.US_ASCII), CONTENT, 0100644, 2);
        cpioEntry(out, "TRAILER!!!".getBytes(StandardCharsets.US_ASCII), new byte[0], 0);
        Path path = temp.resolve("hardlink.cpio");
        Files.write(path, out.toByteArray());

        IOException failure = assertThrows(IOException.class, () -> Locator.file(path).asArchiveDirectory());
        assertTrue(failure.getMessage().contains("Hard-linked CPIO"), failure::getMessage);
    }

    private static byte[] cpio() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        cpioEntry(out, NAME.getBytes(StandardCharsets.UTF_8), CONTENT, 0100644);
        cpioEntry(out, "TRAILER!!!".getBytes(StandardCharsets.US_ASCII), new byte[0], 0);
        return out.toByteArray();
    }

    private static void cpioEntry(ByteArrayOutputStream out, byte[] name, byte[] data, int mode) throws IOException {
        cpioEntry(out, name, data, mode, 1);
    }

    private static void cpioEntry(ByteArrayOutputStream out, byte[] name, byte[] data, int mode, int linkCount)
            throws IOException {
        byte[] nulName = Arrays.copyOf(name, name.length + 1);
        out.write("070701".getBytes(StandardCharsets.US_ASCII));
        String[] fields = {"00000001", String.format("%08X", mode), "00000000", "00000000",
                String.format("%08X", linkCount),
                "00000000", String.format("%08X", data.length), "00000000", "00000000", "00000000",
                "00000000", String.format("%08X", nulName.length), "00000000"};
        for (String field : fields) out.write(field.getBytes(StandardCharsets.US_ASCII));
        out.write(nulName);
        align4(out);
        out.write(data);
        align4(out);
    }

    private static void align4(ByteArrayOutputStream out) {
        while ((out.size() & 3) != 0) out.write(0);
    }

    private static byte[] lzh() throws IOException {
        Charset cp932 = Charset.forName("windows-31j");
        byte[] name = NAME.getBytes(cp932);
        int headerSize = name.length + 22;
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        header.write("-lh0-".getBytes(StandardCharsets.US_ASCII));
        le32(header, CONTENT.length);
        le32(header, CONTENT.length);
        le32(header, 0);
        header.write(0x20);
        header.write(0);
        header.write(name.length);
        header.write(name);
        le16(header, crc16(CONTENT));
        byte[] bytes = header.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(headerSize);
        int sum = 0;
        for (byte b : bytes) sum = (sum + (b & 0xff)) & 0xff;
        out.write(sum);
        out.write(bytes);
        out.write(CONTENT);
        out.write(0);
        return out.toByteArray();
    }

    private static byte[] lzhWithExtensions(int level) throws IOException {
        Charset cp932 = Charset.forName("windows-31j");
        byte[] filename = "ソ.txt".getBytes(cp932);
        byte[] directory = "資料".getBytes(cp932);
        int fileExtensionSize = filename.length + 3;
        int directoryExtensionSize = directory.length + 4; // includes the 0xff separator
        byte[] baseName = "fallback.txt".getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        header.write(0); header.write(0);
        header.write("-lh0-".getBytes(StandardCharsets.US_ASCII));
        le32(header, CONTENT.length + (level == 1 ? fileExtensionSize + directoryExtensionSize : 0));
        le32(header, CONTENT.length);
        le32(header, 0);
        header.write(0x20);
        header.write(level);
        if (level == 1) {
            header.write(baseName.length);
            header.write(baseName);
        }
        le16(header, crc16(CONTENT));
        header.write('M');
        le16(header, directoryExtensionSize);
        int baseSize = header.size();
        header.write(0x02);
        header.write(directory);
        header.write(0xff);
        le16(header, fileExtensionSize);
        header.write(0x01);
        header.write(filename);
        le16(header, 0);
        byte[] bytes = header.toByteArray();
        if (level == 1) {
            bytes[0] = (byte) (baseSize - 2);
            for (int i = 2; i < baseSize; i++) bytes[1] += bytes[i];
        } else {
            bytes[0] = (byte) bytes.length;
            bytes[1] = (byte) (bytes.length >>> 8);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(bytes);
        out.write(CONTENT);
        out.write(lzh()); // another entry, to verify the next header is reached
        return out.toByteArray();
    }

    private static int crc16(byte[] data) {
        int crc = 0;
        for (byte value : data) {
            crc ^= value & 0xff;
            for (int bit = 0; bit < 8; bit++) crc = (crc & 1) != 0 ? (crc >>> 1) ^ 0xA001 : crc >>> 1;
        }
        return crc;
    }

    private static byte[] cab() throws IOException {
        byte[] name = NAME.getBytes(StandardCharsets.UTF_8);
        int fileOffset = 44;
        int dataOffset = fileOffset + 16 + name.length + 1;
        int cabinetSize = dataOffset + 8 + CONTENT.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write("MSCF".getBytes(StandardCharsets.US_ASCII));
        le32(out, 0);
        le32(out, cabinetSize);
        le32(out, 0);
        le32(out, fileOffset);
        le32(out, 0);
        out.write(3); out.write(1);
        le16(out, 1); le16(out, 1); le16(out, 0);
        out.write(0); out.write(0); out.write(0); out.write(0);
        le32(out, dataOffset);
        le16(out, 1);
        le16(out, 0);
        le32(out, CONTENT.length);
        le32(out, 0);
        le16(out, 0);
        le16(out, 0);
        le16(out, 0x5821);
        le16(out, 0x80); // UTF-8 filename flag
        out.write(name); out.write(0);
        le32(out, 0); // CFDATA checksum
        le16(out, CONTENT.length);
        le16(out, CONTENT.length);
        out.write(CONTENT);
        return out.toByteArray();
    }

    private static void le16(ByteArrayOutputStream out, int value) {
        out.write(value); out.write(value >>> 8);
    }

    private static void le32(ByteArrayOutputStream out, int value) {
        le16(out, value); le16(out, value >>> 16);
    }
}
