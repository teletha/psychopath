/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 */
package psychopath;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Reads LZH entry names without depending on the host's OEM code page. */
final class LzhNames {
    private static final int MAX_EXTENSIONS = 256;
    private static final Charset CP932 = Charset.forName("windows-31j");

    private LzhNames() {
    }

    /**
     * Reads only the names, in the same order as the native reader's entries.
     * Packed file data is skipped and the channel position is restored.
     *
     * @param channel channel for an LZH archive already opened by the native reader
     * @param itemCount number of entries found by the native reader
     * @return archive paths decoded from UTF-8 or legacy Windows-31J
     * @throws IOException if a header is malformed, a name cannot be decoded, or reading fails
     */
    static List<String> read(SeekableByteChannel channel, int itemCount) throws IOException {
        long originalPosition = channel.position();
        try {
            channel.position(0);
            List<String> names = new ArrayList<>(itemCount);
            for (int i = 0; i < itemCount; i++) names.add(readEntry(channel));
            return names;
        } finally {
            channel.position(originalPosition);
        }
    }

    private static String readEntry(SeekableByteChannel channel) throws IOException {
        byte[] prefix = readBytes(channel, 24);
        int level = prefix[20] & 0xff;
        long packedSize = uint32(prefix, 7);
        if (level > 2) throw new IOException("Unsupported LZH header level: " + level);

        byte[] baseName = null;
        int next = 0;
        if (level < 2) {
            int size = (prefix[0] & 0xff) + 2;
            int nameEnd = 22 + (prefix[21] & 0xff);
            if (nameEnd + (level == 0 ? 2 : 5) > size) throw new IOException("Invalid LZH base header");
            byte[] base = Arrays.copyOf(prefix, size);
            ByteBuffer rest = ByteBuffer.wrap(base, prefix.length, size - prefix.length);
            readFully(channel, rest);
            baseName = Arrays.copyOfRange(base, 22, nameEnd);
            if (level == 1) next = uint16(base, nameEnd + 3);
        } else {
            if (uint16(prefix, 0) < 24) throw new IOException("Invalid LZH level-2 header");
            next = uint16(readBytes(channel, 2), 0);
        }
        long baseEnd = channel.position();

        byte[] fileName = null;
        byte[] dirName = null;
        for (int i = 0; next != 0; i++) {
            if (i == MAX_EXTENSIONS || next < 3) throw new IOException("Invalid LZH extension chain");
            byte[] extension = readBytes(channel, next);
            int type = extension[0] & 0xff;
            if (type == 1 && fileName == null) fileName = Arrays.copyOfRange(extension, 1, next - 2);
            if (type == 2 && dirName == null) dirName = Arrays.copyOfRange(extension, 1, next - 2);
            next = uint16(extension, next - 2);
        }

        // Level 1 counts extension headers in packed size; level 2 does not.
        long headersEnd = channel.position();
        long nextEntry = (level == 2 ? headersEnd : baseEnd) + packedSize;
        if (nextEntry < headersEnd || nextEntry > channel.size()) throw new IOException("Invalid LZH payload boundary");
        channel.position(nextEntry);

        String name = decode(fileName == null ? baseName : fileName);
        if (dirName == null) return name;
        for (int i = 0; i < dirName.length; i++) if (dirName[i] == (byte) 0xff) dirName[i] = '/';
        String dir = decode(dirName);
        return dir.isEmpty() || dir.endsWith("/") || dir.endsWith("\\") ? dir + name : dir + "/" + name;
    }

    private static byte[] readBytes(SeekableByteChannel channel, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        readFully(channel, buffer);
        return buffer.array();
    }

    private static void readFully(SeekableByteChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) throw new IOException("Truncated LZH header");
        }
    }

    private static int uint16(byte[] bytes, int offset) {
        return (bytes[offset] & 0xff) | ((bytes[offset + 1] & 0xff) << 8);
    }

    private static long uint32(byte[] bytes, int offset) {
        return (bytes[offset] & 0xffL)
                | ((bytes[offset + 1] & 0xffL) << 8)
                | ((bytes[offset + 2] & 0xffL) << 16)
                | ((bytes[offset + 3] & 0xffL) << 24);
    }

    private static String decode(byte[] bytes) throws IOException {
        if (bytes == null) return "";
        int length = 0;
        while (length < bytes.length && bytes[length] != 0) length++;
        ByteBuffer name = ByteBuffer.wrap(bytes, 0, length);
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(name).toString();
        } catch (CharacterCodingException ignored) {
            name.rewind();
            try {
                return CP932.newDecoder().decode(name).toString();
            } catch (CharacterCodingException e) {
                throw new IOException("LZH name is neither valid UTF-8 nor Windows-31J", e);
            }
        }
    }
}
