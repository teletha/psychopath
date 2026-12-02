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
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.Date;
import java.util.List;

import net.sf.sevenzipjbinding.IOutCreateCallback;
import net.sf.sevenzipjbinding.IOutItemAllFormats;
import net.sf.sevenzipjbinding.IOutUpdateArchive;
import net.sf.sevenzipjbinding.IInArchive;
import net.sf.sevenzipjbinding.ISequentialInStream;
import net.sf.sevenzipjbinding.ArchiveFormat;
import net.sf.sevenzipjbinding.SevenZip;
import net.sf.sevenzipjbinding.SevenZipException;
import net.sf.sevenzipjbinding.impl.OutItemFactory;
import net.sf.sevenzipjbinding.impl.RandomAccessFileOutStream;
import java.io.RandomAccessFile;

/** Updates 7z entries with the SevenZipJBinding update API without repacking untouched data. */
final class ArchiveUpdater {

    /** Supplies replacement content. */
    @FunctionalInterface
    interface Source {
        InputStream open() throws IOException;
    }

    /** Kind of change applied to one output item. */
    enum Kind {
        KEEP, ADD_FILE, ADD_DIRECTORY, REPLACE_FILE, REPLACE_DIRECTORY, REPLACE_PROPERTIES
    }

    /** One output item in the updated archive. */
    record Operation(Kind kind, int oldIndex, String path, long size, FileTime modified, Source data) {
    }

    private ArchiveUpdater() {
    }

    /** Keeps an existing item unchanged. */
    static Operation keep(int oldIndex) {
        return new Operation(Kind.KEEP, oldIndex, null, 0, null, null);
    }

    /** Adds a new file. */
    static Operation addFile(String path, long size, FileTime modified, Source data) {
        return new Operation(Kind.ADD_FILE, -1, path, size, modified, data);
    }

    /** Adds a new directory. */
    static Operation addDirectory(String path, FileTime modified) {
        return new Operation(Kind.ADD_DIRECTORY, -1, path, 0, modified, null);
    }

    /** Replaces an existing file's data and properties. */
    static Operation replaceFile(int oldIndex, String path, long size, FileTime modified, Source data) {
        return new Operation(Kind.REPLACE_FILE, oldIndex, path, size, modified, data);
    }

    /** Changes an existing directory's properties. */
    static Operation replaceDirectory(int oldIndex, String path, FileTime modified) {
        return new Operation(Kind.REPLACE_DIRECTORY, oldIndex, path, 0, modified, null);
    }

    /** Changes properties without replacing the entry's data. */
    static Operation replaceProperties(int oldIndex, String path, FileTime modified) {
        return new Operation(Kind.REPLACE_PROPERTIES, oldIndex, path, 0, modified, null);
    }

    /** Rewrites an archive from the supplied output-item plan. The caller owns {@code content}. */
    static void update(Path source, Path content, Tarball tarball, List<Operation> operations) throws IOException {
        SevenZipRuntime.initialize();
        Path parent = source.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path staging = Files.createTempFile(parent, "psychopath-archive-update-", ".tmp");
        Path compressed = null;
        try {
            try (SeekableByteChannel input = Files.newByteChannel(content, StandardOpenOption.READ);
                    IInArchive archive = tarball == null ? SevenZip.openInArchive(null, new ChannelStream(input))
                            : SevenZip.openInArchive(ArchiveFormat.TAR, new ChannelStream(input));
                    RandomAccessFile output = new RandomAccessFile(staging.toFile(), "rw");
                    RandomAccessFileOutStream stream = new RandomAccessFileOutStream(output)) {
                output.setLength(0);
                IOutUpdateArchive<IOutItemAllFormats> out = archive.getConnectedOutArchive();
                out.updateItems(stream, operations.size(), new Callback(operations));
            } catch (SevenZipException e) {
                throw new IOException("Failed to update archive " + source, e);
            }
            if (tarball != null && tarball.compressed()) {
                if (!tarball.writable()) throw new IOException("No encoder available for TAR format " + tarball);
                compressed = Files.createTempFile(parent, "psychopath-tar-update-", ".tmp");
                tarball.compress(staging, compressed);
                ArchiveWriter.replace(compressed, source);
            } else {
                ArchiveWriter.replace(staging, source);
            }
        } finally {
            if (compressed != null) Files.deleteIfExists(compressed);
            Files.deleteIfExists(staging);
        }
    }

    private static final class Callback implements IOutCreateCallback<IOutItemAllFormats> {
        private final List<Operation> operations;

        Callback(List<Operation> operations) {
            this.operations = operations;
        }

        @Override
        public IOutItemAllFormats getItemInformation(int index, OutItemFactory<IOutItemAllFormats> factory) throws SevenZipException {
            Operation operation = operations.get(index);
            IOutItemAllFormats item;
            switch (operation.kind()) {
            case KEEP:
                return factory.createOutItem(operation.oldIndex());
            case REPLACE_FILE:
            case REPLACE_DIRECTORY:
            case REPLACE_PROPERTIES:
                item = factory.createOutItemAndCloneProperties(operation.oldIndex());
                item.setUpdateIsNewProperties(true);
                if (operation.kind() != Kind.REPLACE_PROPERTIES) {
                    item.setUpdateIsNewData(true);
                    if (operation.kind() == Kind.REPLACE_FILE) item.setDataSize(operation.size());
                }
                break;
            case ADD_DIRECTORY:
                item = factory.createOutItem();
                item.setPropertyIsDir(true);
                item.setDataSize(0L);
                break;
            default:
                item = factory.createOutItem();
                item.setPropertyIsDir(false);
                item.setDataSize(operation.size());
                break;
            }
            if (operation.path() != null)
                item.setPropertyPath(operation.path().replace('\\', '/').replaceFirst("^/+", ""));
            if (operation.modified() != null)
                item.setPropertyLastModificationTime(new Date(operation.modified().toMillis()));
            return item;
        }

        @Override
        public ISequentialInStream getStream(int index) throws SevenZipException {
            Operation operation = operations.get(index);
            if (operation.kind() != Kind.ADD_FILE && operation.kind() != Kind.REPLACE_FILE)
                return null;
            try {
                InputStream input = operation.data().open();
                return new ISequentialInStream() {
                    @Override
                    public int read(byte[] data) throws SevenZipException {
                        try {
                            int count = input.read(data);
                            return count < 0 ? 0 : count;
                        } catch (IOException e) {
                            throw new SevenZipException(e);
                        }
                    }

                    @Override
                    public void close() throws IOException {
                        input.close();
                    }
                };
            } catch (IOException e) {
                throw new SevenZipException(e);
            }
        }

        @Override
        public void setOperationResult(boolean successful) throws SevenZipException {
            if (!successful) throw new SevenZipException("Failed to update 7z entry");
        }

        @Override
        public void setTotal(long total) {
        }

        @Override
        public void setCompleted(long complete) {
        }
    }

    private static final class ChannelStream implements net.sf.sevenzipjbinding.IInStream {
        private final SeekableByteChannel channel;

        ChannelStream(SeekableByteChannel channel) {
            this.channel = channel;
        }

        @Override
        public synchronized int read(byte[] data) throws SevenZipException {
            try {
                int count = channel.read(ByteBuffer.wrap(data));
                return count < 0 ? 0 : count;
            } catch (IOException e) {
                throw new SevenZipException(e);
            }
        }

        @Override
        public synchronized long seek(long offset, int origin) throws SevenZipException {
            try {
                long base = switch (origin) {
                case 0 -> 0;
                case 1 -> channel.position();
                case 2 -> channel.size();
                default -> throw new IOException("Invalid seek origin: " + origin);
                };
                long position = Math.addExact(base, offset);
                if (position < 0) throw new IOException("Seek before archive start");
                channel.position(position);
                return position;
            } catch (IOException | ArithmeticException e) {
                throw new SevenZipException(e);
            }
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }
}
