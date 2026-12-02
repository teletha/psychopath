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
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.sf.sevenzipjbinding.IOutCreateArchive;
import net.sf.sevenzipjbinding.IOutFeatureSetLevel;
import net.sf.sevenzipjbinding.IOutCreateCallback;
import net.sf.sevenzipjbinding.IOutItemAllFormats;
import net.sf.sevenzipjbinding.ISequentialInStream;
import net.sf.sevenzipjbinding.SevenZip;
import net.sf.sevenzipjbinding.SevenZipException;
import net.sf.sevenzipjbinding.impl.OutItemFactory;
import net.sf.sevenzipjbinding.impl.RandomAccessFileOutStream;

/**
 * Creates archives with the SevenZipJBinding native engine. Output is built in
 * temporary staging files and then published by replacement move, preferring
 * an atomic move where the filesystem supports it.
 */
final class ArchiveWriter {

    /** Opens the content stream for one regular-file entry. */
    @FunctionalInterface
    interface Source {
        InputStream open() throws IOException;
    }

    /**
     * One entry to write into an archive.
     *
     * @param path normalized archive-relative path
     * @param directory whether the item is a directory
     * @param size declared uncompressed size
     * @param modified optional modification time
     * @param data content source for files; {@code null} for directories
     */
    record Item(String path, boolean directory, long size, FileTime modified, Source data) {
    }

    /** Prevents construction of this utility class. */
    private ArchiveWriter() {
    }

    /**
     * Creates a regular-file entry, normalizing and validating its path.
     *
     * @param path archive-relative path
     * @param size expected content size
     * @param modified optional modification time
     * @param data content source
     * @return normalized file item
     * @throws IOException if the path is unsafe
     */
    static Item file(String path, long size, FileTime modified, Source data) throws IOException {
        return new Item(normalize(path), false, Math.max(0, size), modified, data);
    }

    /**
     * Creates a directory entry.
     *
     * @param path archive-relative path
     * @param modified optional modification time
     * @return normalized directory item
     * @throws IOException if the path is unsafe
     */
    static Item directory(String path, FileTime modified) throws IOException {
        return new Item(normalize(path), true, 0, modified, null);
    }

    /**
     * Writes entries in the format inferred from the target suffix, replacing
     * any existing target only after successful staging. TAR compound suffixes
     * produce TAR, optionally compressed; other targets produce 7z.
     *
     * @param target output archive path
     * @param items entries to write; duplicate normalized names are rejected
     * @throws IOException if writing or publication fails
     */
    static void write(Path target, List<Item> items) throws IOException {
        Set<String> names = new HashSet<>();
        for (Item item : items) {
            if (!names.add(item.path())) throw new IOException("Duplicate archive entry: " + item.path());
        }

        Path parent = target.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Tarball tarball = Tarball.of(target);
        if (tarball != null) {
            if (!tarball.writable()) throw new IOException("No encoder available for TAR format " + tarball);
            Path plain = Files.createTempFile(parent, "psychopath-tar-write-", ".tar");
            try {
                writeArchive(plain, net.sf.sevenzipjbinding.ArchiveFormat.TAR, items);
                if (tarball.compressed()) {
                    Path compressed = Files.createTempFile(parent, "psychopath-tar-compress-", ".tmp");
                    try {
                        tarball.compress(plain, compressed);
                        replace(compressed, target);
                    } finally {
                        Files.deleteIfExists(compressed);
                    }
                } else {
                    replace(plain, target);
                }
            } finally {
                Files.deleteIfExists(plain);
            }
            return;
        }
        Path staging = Files.createTempFile(parent, "psychopath-7z-write-", ".tmp");
        try {
            writeArchive(staging, net.sf.sevenzipjbinding.ArchiveFormat.SEVEN_ZIP, items);
            replace(staging, target);
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    /** Publishes a completed staging file, falling back when atomic moves are unsupported. */
    static void replace(Path staging, Path target) throws IOException {
        try {
            Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void writeArchive(Path target, net.sf.sevenzipjbinding.ArchiveFormat format, List<Item> items) throws IOException {
        SevenZipRuntime.initialize();
        try (RandomAccessFile file = new RandomAccessFile(target.toFile(), "rw");
                RandomAccessFileOutStream stream = new RandomAccessFileOutStream(file);
                IOutCreateArchive<IOutItemAllFormats> archive = SevenZip.openOutArchive(format)) {
            file.setLength(0);
            if (archive instanceof IOutFeatureSetLevel level) level.setLevel(7);
            archive.createArchive(stream, items.size(), new Callback(items));
        } catch (SevenZipException e) {
            throw new IOException("Failed to create " + format + " archive " + target, e);
        }
    }

    private static String normalize(String path) throws IOException {
        if (path == null || path.isEmpty()) throw new IOException("Empty archive entry path");
        String value = path.replace('\\', '/');
        while (value.startsWith("/")) value = value.substring(1);
        if (value.isEmpty() || value.matches("^[A-Za-z]:.*") || value.indexOf(':') >= 0)
            throw new IOException("Unsafe archive entry path: " + path);
        for (String part : value.split("/")) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.endsWith(" ") || part.endsWith("."))
                throw new IOException("Unsafe archive entry path: " + path);
        }
        return value;
    }

    private static final class Callback implements IOutCreateCallback<IOutItemAllFormats> {
        private final List<Item> items;

        Callback(List<Item> items) {
            this.items = items;
        }

        @Override
        public IOutItemAllFormats getItemInformation(int index, OutItemFactory<IOutItemAllFormats> factory) throws SevenZipException {
            Item item = items.get(index);
            IOutItemAllFormats entry = factory.createOutItem();
            entry.setPropertyPath(item.path());
            entry.setPropertyIsDir(item.directory());
            entry.setDataSize(item.directory() ? 0L : item.size());
            if (item.modified() != null)
                entry.setPropertyLastModificationTime(new java.util.Date(item.modified().toMillis()));
            return entry;
        }

        @Override
        public ISequentialInStream getStream(int index) throws SevenZipException {
            Item item = items.get(index);
            if (item.directory()) return null;
            try {
                InputStream input = item.data().open();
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
            if (!successful) throw new SevenZipException("Failed to write 7z entry");
        }

        @Override
        public void setTotal(long total) {
        }

        @Override
        public void setCompleted(long complete) {
        }
    }
}
