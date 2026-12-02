/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 */
package psychopath;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.CRC32;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RarEncodingTest {
    private static final String NAME = "資料/ソ_日本語.txt";
    private static final byte[] CONTENT = "RAR payload\n".getBytes(StandardCharsets.US_ASCII);

    @TempDir
    Path temp;

    @Test
    void rar4PreservesUnicodeEntryPath() throws Exception {
        check("rar4", rar4());
    }

    @Test
    void rar5PreservesUtf8EntryPath() throws Exception {
        check("rar5", rar5());
    }

    private void check(String format, byte[] fixture) throws Exception {
        Path path = temp.resolve(format + ".rar");
        Files.write(path, fixture);
        File archive = Locator.file(path);
        Directory root = archive.asArchiveDirectory();
        try (var filesystem = root.asJavaPath().getFileSystem()) {
            assertEquals(List.of(NAME), root.walkFile().map(file -> root.asJavaPath().relativize(file.asJavaPath()).toString()).toList());
            assertArrayEquals(CONTENT, root.file(NAME).bytes());
        }
        Directory output = Locator.directory(temp.resolve("unpacked"));
        archive.unpackTo(output);
        assertArrayEquals(CONTENT, output.file(NAME).bytes());
    }

    /** Builds a RAR4 fixture with the Unicode filename field and one stored entry. */
    private static byte[] rar4() {
        var archive = new ByteArrayOutputStream();
        archive.writeBytes(HexFormat.of().parseHex("526172211a0700"));
        rar4Block(archive, 0x73, 0, new byte[6]);

        String windowsName = NAME.replace('/', '\\');
        var name = new ByteArrayOutputStream();
        name.writeBytes("fallback.txt".getBytes(StandardCharsets.US_ASCII));
        name.write(0); // separator between legacy name and Unicode name
        name.write(0); // fallback high byte
        for (int i = 0; i < windowsName.length(); i++) {
            if (i % 4 == 0) name.write(0xaa); // four mode-2 commands: read a UTF-16 code unit
            littleEndian(name, windowsName.charAt(i), 2);
        }

        var file = new ByteArrayOutputStream();
        littleEndian(file, CONTENT.length, 4); // packed size
        littleEndian(file, CONTENT.length, 4); // unpacked size
        file.write(2); // Windows host
        crc32(file, CONTENT);
        littleEndian(file, 0x58210000, 4); // DOS modification time
        file.writeBytes(new byte[] {20, 0x30}); // unpack version and stored method
        littleEndian(file, name.size(), 2);
        littleEndian(file, 0x20, 4); // Windows archive attribute
        file.writeBytes(name.toByteArray());
        rar4Block(archive, 0x74, 0x8200, file.toByteArray());
        archive.writeBytes(CONTENT);
        rar4Block(archive, 0x7b, 0, new byte[0]);
        return archive.toByteArray();
    }

    private static void rar4Block(ByteArrayOutputStream archive, int type, int flags, byte[] body) {
        var header = new ByteArrayOutputStream();
        header.write(type);
        littleEndian(header, flags, 2);
        littleEndian(header, body.length + 7, 2);
        header.writeBytes(body);
        byte[] bytes = header.toByteArray();
        littleEndian(archive, checksum(bytes), 2);
        archive.writeBytes(bytes);
    }

    /** Builds a RAR5 fixture with one stored entry; no RAR encoder is needed. */
    private static byte[] rar5() {
        var archive = new ByteArrayOutputStream();
        archive.writeBytes(HexFormat.of().parseHex("526172211a070100"));
        block(archive, new byte[] {1, 0, 0}); // archive header

        var file = new ByteArrayOutputStream();
        file.writeBytes(new byte[] {2, 2}); // file header with a data area
        vint(file, CONTENT.length);
        file.write(4); // file CRC present
        vint(file, CONTENT.length);
        file.write(0x20); // Windows archive attribute
        crc32(file, CONTENT);
        file.writeBytes(new byte[] {0, 0}); // stored compression method and Windows host
        byte[] name = NAME.getBytes(StandardCharsets.UTF_8);
        vint(file, name.length);
        file.writeBytes(name);
        block(archive, file.toByteArray());
        archive.writeBytes(CONTENT);
        block(archive, new byte[] {5, 0, 0}); // end of archive
        return archive.toByteArray();
    }

    private static void block(ByteArrayOutputStream archive, byte[] body) {
        var header = new ByteArrayOutputStream();
        vint(header, body.length);
        header.writeBytes(body);
        byte[] bytes = header.toByteArray();
        crc32(archive, bytes);
        archive.writeBytes(bytes);
    }

    private static void vint(ByteArrayOutputStream stream, int value) {
        while (value >= 0x80) {
            stream.write(value | 0x80);
            value >>>= 7;
        }
        stream.write(value);
    }

    private static void crc32(ByteArrayOutputStream stream, byte[] bytes) {
        littleEndian(stream, checksum(bytes), 4);
    }

    private static long checksum(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }

    private static void littleEndian(ByteArrayOutputStream stream, long value, int size) {
        for (int i = 0; i < size; i++) stream.write((int) (value >>> (8 * i)));
    }
}
