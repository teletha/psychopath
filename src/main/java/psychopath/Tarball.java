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

/**
 * Describes supported TAR stream codecs. Compound TAR suffixes identify both the
 * TAR container and its outer compression codec; standalone compression files
 * (for example {@code .gz} or {@code .xz}) are not classified as archives.
 */
enum Tarball {
    TAR(null, true),
    GZIP(ArchiveFormat.GZIP, true),
    BZIP2(ArchiveFormat.BZIP2, true),
    XZ(ArchiveFormat.XZ, true),
    LZMA(ArchiveFormat.LZMA, false),
    Z(ArchiveFormat.Z, false),
    /** Reserved sentinel; current suffix detection returns only explicit codecs. */
    AUTO(null, false);

    private final ArchiveFormat format;
    private final boolean writable;

    /** Creates a codec descriptor. */
    Tarball(ArchiveFormat format, boolean writable) {
        this.format = format;
        this.writable = writable;
    }

    /**
     * Infers the TAR codec from a recognized compound filename suffix.
     *
     * @param source candidate archive path
     * @return matching codec, or {@code null} when the filename is unsupported
     */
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

    /** Whether this codec adds a compression layer around TAR. */
    boolean compressed() {
        return this != TAR;
    }

    /** Whether this codec can currently be used to create an archive. */
    boolean writable() {
        return writable;
    }

    /**
     * Decompresses this codec's input to a temporary seekable TAR file.
     * The caller owns the returned file and must delete it when finished.
     *
     * @param source compressed archive
     * @return temporary plain TAR file
     * @throws IOException if decompression fails
     */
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

    /**
     * Compresses a plain TAR stream into the supplied output file.
     *
     * @param tar plain TAR input
     * @param output destination, which is truncated
     * @throws IOException if this codec is not writable or compression fails
     */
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
