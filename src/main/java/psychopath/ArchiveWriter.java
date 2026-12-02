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

import net.sf.sevenzipjbinding.IOutCreateArchive7z;
import net.sf.sevenzipjbinding.IOutCreateCallback;
import net.sf.sevenzipjbinding.IOutItem7z;
import net.sf.sevenzipjbinding.ISequentialInStream;
import net.sf.sevenzipjbinding.SevenZip;
import net.sf.sevenzipjbinding.SevenZipException;
import net.sf.sevenzipjbinding.impl.OutItemFactory;
import net.sf.sevenzipjbinding.impl.RandomAccessFileOutStream;

/** Creates 7z archives with the SevenZipJBinding native engine. */
final class ArchiveWriter {

    /** Supplies the content of one entry. */
    @FunctionalInterface
    interface Source {
        InputStream open() throws IOException;
    }

    /** One entry to write into a 7z archive. */
    record Item(String path, boolean directory, long size, FileTime modified, Source data) {
    }

    private ArchiveWriter() {
    }

    /** Creates a regular-file entry. */
    static Item file(String path, long size, FileTime modified, Source data) throws IOException {
        return new Item(normalize(path), false, Math.max(0, size), modified, data);
    }

    /** Creates a directory entry. */
    static Item directory(String path, FileTime modified) throws IOException {
        return new Item(normalize(path), true, 0, modified, null);
    }

    /** Writes the supplied entries to a 7z archive, replacing any existing target. */
    static void write(Path target, List<Item> items) throws IOException {
        SevenZipRuntime.initialize();
        Set<String> names = new HashSet<>();
        for (Item item : items) {
            if (!names.add(item.path())) throw new IOException("Duplicate archive entry: " + item.path());
        }

        Path parent = target.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path staging = Files.createTempFile(parent, "psychopath-7z-write-", ".tmp");
        boolean complete = false;
        try (RandomAccessFile file = new RandomAccessFile(staging.toFile(), "rw");
                RandomAccessFileOutStream stream = new RandomAccessFileOutStream(file);
                IOutCreateArchive7z archive = SevenZip.openOutArchive7z()) {
            file.setLength(0);
            archive.setLevel(7);
            archive.createArchive(stream, items.size(), new Callback(items));
            complete = true;
        } catch (SevenZipException e) {
            throw new IOException("Failed to create 7z archive " + target, e);
        } finally {
            if (!complete) Files.deleteIfExists(staging);
        }
        try {
            Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING);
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

    private static final class Callback implements IOutCreateCallback<IOutItem7z> {
        private final List<Item> items;

        Callback(List<Item> items) {
            this.items = items;
        }

        @Override
        public IOutItem7z getItemInformation(int index, OutItemFactory<IOutItem7z> factory) throws SevenZipException {
            Item item = items.get(index);
            IOutItem7z entry = factory.createOutItem();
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
