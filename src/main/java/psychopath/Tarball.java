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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import net.sf.sevenzipjbinding.ArchiveFormat;
import net.sf.sevenzipjbinding.ExtractOperationResult;
import net.sf.sevenzipjbinding.IInArchive;
import net.sf.sevenzipjbinding.IOutCreateArchive;
import net.sf.sevenzipjbinding.IOutCreateCallback;
import net.sf.sevenzipjbinding.IOutItemAllFormats;
import net.sf.sevenzipjbinding.ISequentialInStream;
import net.sf.sevenzipjbinding.ISequentialOutStream;
import net.sf.sevenzipjbinding.SevenZip;
import net.sf.sevenzipjbinding.SevenZipException;
import net.sf.sevenzipjbinding.impl.OutItemFactory;

/** Compression codecs accepted around a TAR stream. */
enum Tarball {
    TAR(null, true),
    GZIP(ArchiveFormat.GZIP, true),
    BZIP2(ArchiveFormat.BZIP2, true),
    XZ(ArchiveFormat.XZ, true),
    LZMA(ArchiveFormat.LZMA, false),
    Z(ArchiveFormat.Z, false),
    AUTO(null, false);

    private final ArchiveFormat format;
    private final boolean writable;

    Tarball(ArchiveFormat format, boolean writable) {
        this.format = format;
        this.writable = writable;
    }

    static Tarball of(Path source) {
        Path fileName = source.getFileName();
        if (fileName == null) return null;
        String name = fileName.toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".tar")) return TAR;
        if (name.endsWith(".tgz") || name.endsWith(".tar.gz")) return GZIP;
        if (name.endsWith(".tbz") || name.endsWith(".tbz2") || name.endsWith(".tar.bz2")) return BZIP2;
        if (name.endsWith(".txz") || name.endsWith(".tar.xz")) return XZ;
        if (name.endsWith(".tlz") || name.endsWith(".tar.lzma")) return LZMA;
        if (name.endsWith(".taz") || name.endsWith(".tar.z")) return Z;
        return null;
    }

    boolean compressed() {
        return this != TAR;
    }

    boolean writable() {
        return writable;
    }

    Path decompress(Path source) throws IOException {
        Path output = Files.createTempFile("psychopath-tar-", ".tar");
        IOException failure = null;
        try (SeekableByteChannel channel = Files.newByteChannel(source);
                IInArchive archive = SevenZip.openInArchive(format, new Archiver7.ChannelInStream(channel));
                SeekableByteChannel target = Files.newByteChannel(output, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
            if (archive.getNumberOfItems() != 1)
                throw new IOException("Expected one compressed TAR stream in " + source);
            ExtractOperationResult result = archive.extractSlow(0, bytes -> {
                try {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) target.write(buffer);
                    return bytes.length;
                } catch (IOException e) {
                    throw new SevenZipException(e);
                }
            });
            if (result != ExtractOperationResult.OK) throw new IOException("Unable to decompress " + source + ": " + result);
        } catch (SevenZipException e) {
            failure = new IOException("Unable to decompress " + source, e);
        } catch (IOException e) {
            failure = e;
        } catch (RuntimeException | Error e) {
            try {
                Files.deleteIfExists(output);
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
        if (failure == null) {
            return output;
        }
        try {
            Files.deleteIfExists(output);
        } catch (IOException cleanup) {
            failure.addSuppressed(cleanup);
        }
        throw failure;
    }

    void compress(Path tar, Path output) throws IOException {
        if (format == null || this == TAR) throw new IOException("No writable compressor for " + this);
        long size = Files.size(tar);
        try (SeekableByteChannel channel = Files.newByteChannel(tar);
                SeekableByteChannel target = Files.newByteChannel(output, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING);
                IOutCreateArchive<IOutItemAllFormats> archive = SevenZip.openOutArchive(format)) {
            archive.createArchive(new ChannelOutStream(target), 1, new CreateCallback(channel, size));
        } catch (SevenZipException e) {
            throw new IOException("Unable to compress TAR " + tar, e);
        }
    }

    private static final class CreateCallback implements IOutCreateCallback<IOutItemAllFormats> {
        private final SeekableByteChannel input;
        private final long size;

        CreateCallback(SeekableByteChannel input, long size) {
            this.input = input;
            this.size = size;
        }

        @Override
        public IOutItemAllFormats getItemInformation(int index, OutItemFactory<IOutItemAllFormats> factory) {
            IOutItemAllFormats item = factory.createOutItem();
            item.setPropertyPath("archive.tar");
            item.setDataSize(size);
            return item;
        }

        @Override
        public ISequentialInStream getStream(int index) {
            return new ISequentialInStream() {
                @Override
                public int read(byte[] data) throws SevenZipException {
                    try {
                        int read = input.read(ByteBuffer.wrap(data));
                        return read < 0 ? 0 : read;
                    } catch (IOException e) {
                        throw new SevenZipException(e);
                    }
                }

                @Override
                public void close() {
                }
            };
        }

        @Override
        public void setOperationResult(boolean successful) throws SevenZipException {
            if (!successful) throw new SevenZipException("Failed to compress TAR stream");
        }

        @Override
        public void setTotal(long total) {
        }

        @Override
        public void setCompleted(long complete) {
        }
    }

    private static final class ChannelOutStream implements ISequentialOutStream {
        private final SeekableByteChannel channel;

        ChannelOutStream(SeekableByteChannel channel) {
            this.channel = channel;
        }

        @Override
        public int write(byte[] data) throws SevenZipException {
            try {
                ByteBuffer buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) channel.write(buffer);
                return data.length;
            } catch (IOException e) {
                throw new SevenZipException(e);
            }
        }
    }
}
