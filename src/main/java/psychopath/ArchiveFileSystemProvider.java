/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use a copy of this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *          https://opensource.org/licenses/MIT
 */
package psychopath;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.ProviderMismatchException;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileStoreAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** NIO provider for read-only, live archive filesystem mounts. */
final class ArchiveFileSystemProvider extends FileSystemProvider {
    private static final ArchiveFileSystemProvider INSTANCE = new ArchiveFileSystemProvider();

    /** Returns the provider singleton. */
    static ArchiveFileSystemProvider instance() {
        return INSTANCE;
    }

    private final Map<String, java.lang.ref.WeakReference<ArchiveFileSystem>> mounts = new WeakHashMap<>();

    /** Registers a mount without keeping it alive solely through the registry. */
    synchronized void register(ArchiveFileSystem fs) {
        mounts.put(fs.id(), new java.lang.ref.WeakReference<>(fs));
    }

    /** Removes this mount if it is still the registered instance. */
    synchronized void unregister(ArchiveFileSystem fs) {
        java.lang.ref.WeakReference<ArchiveFileSystem> reference = mounts.get(fs.id());
        if (reference != null && reference.get() == fs) mounts.remove(fs.id());
    }

    /** Creates the read-only store view for a mount. */
    FileStore store(ArchiveFileSystem fs) {
        return new FileStore() {
            @Override
            public String name() {
                return "archive:" + fs.source.getFileName();
            }

            @Override
            public String type() {
                return "sevenzip";
            }

            @Override
            public boolean isReadOnly() {
                return true;
            }

            @Override
            public long getTotalSpace() {
                return fs.entries.values().stream().filter(e -> !e.directory()).mapToLong(ArchiveFileSystem.Entry::size).sum();
            }

            @Override
            public long getUsableSpace() {
                return 0;
            }

            @Override
            public long getUnallocatedSpace() {
                return 0;
            }

            @Override
            public boolean supportsFileAttributeView(Class<? extends FileAttributeView> type) {
                return type == BasicFileAttributeView.class;
            }

            @Override
            public boolean supportsFileAttributeView(String name) {
                return "basic".equals(name);
            }

            @Override
            public <V extends FileStoreAttributeView> V getFileStoreAttributeView(Class<V> type) {
                return null;
            }

            @Override
            public Object getAttribute(String attribute) throws IOException {
                return switch (attribute) {
                case "totalSpace" -> getTotalSpace();
                case "usableSpace" -> 0L;
                case "unallocatedSpace" -> 0L;
                case "readonly" -> true;
                case "type" -> type();
                case "volume:label" -> name();
                default -> throw new UnsupportedOperationException(attribute);
                };
            }
        };
    }

    @Override
    public String getScheme() {
        return "sevenzip";
    }

    @Override
    public FileSystem newFileSystem(URI uri, Map<String, ?> env) {
        throw new UnsupportedOperationException();
    }

    /** Looks up an open mount by the identifier in the URI fragment. */
    @Override
    public synchronized FileSystem getFileSystem(URI uri) {
        String id = mountId(uri);
        java.lang.ref.WeakReference<ArchiveFileSystem> reference = mounts.get(id);
        ArchiveFileSystem fs = reference == null ? null : reference.get();
        if (fs == null || !fs.isOpen()) {
            mounts.remove(id);
            throw new FileSystemNotFoundException();
        }
        return fs;
    }

    @Override
    public Path getPath(URI uri) {
        String entry = entry(uri);
        return getFileSystem(uri).getPath("/" + entry);
    }

    /** Returns the live mount identifier from a {@code sevenzip:} URI. */
    private static String mountId(URI uri) {
        String fragment = uri.getFragment();
        if (fragment == null || !fragment.startsWith("mount="))
            throw new IllegalArgumentException("Missing mount identifier: " + uri);
        return fragment.substring("mount=".length());
    }

    /** Returns the decoded entry path following the {@code !/} separator. */
    private static String entry(URI uri) {
        String ssp = uri.getRawSchemeSpecificPart();
        int separator = ssp.lastIndexOf("!/");
        if (separator < 0) throw new IllegalArgumentException("Invalid archive URI: " + uri);
        return decode(ssp.substring(separator + 2));
    }

    private static String decode(String raw) {
        try {
            return URI.create("x:" + raw).getSchemeSpecificPart();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid archive URI component: " + raw, e);
        }
    }

    private static ArchivePath path(Path p) {
        if (!(p instanceof ArchivePath a)) throw new ProviderMismatchException();
        a.fs.ensureOpen();
        return a;
    }

    /** Applies an update plan to a writable mount and re-indexes it. */
    private static void apply(ArchiveFileSystem fs, java.util.List<ArchiveUpdater.Operation> operations) throws IOException {
        synchronized (fs) {
            fs.cancelReaders();
            fs.checkSource();
            ArchiveUpdater.update(fs.source, fs.content(), fs.tarball, operations);
            fs.refresh();
        }
    }

    /** Builds the keep plan for all real entries except the supplied paths. */
    private static java.util.List<ArchiveUpdater.Operation> keep(ArchiveFileSystem fs, java.util.Set<String> excluded) {
        java.util.List<ArchiveUpdater.Operation> operations = new ArrayList<>();
        for (ArchiveFileSystem.Entry entry : fs.entries.values())
            if (entry.index() >= 0 && !excluded.contains(entry.path()))
                operations.add(ArchiveUpdater.keep(entry.index()));
        return operations;
    }

    private static void writable(ArchiveFileSystem fs) {
        if (!fs.writable) throw new ReadOnlyFileSystemException();
    }

    /** Stages output bytes and writes them into the 7z archive when closed. */
    private static final class WriteStream extends java.io.OutputStream {
        private final ArchiveFileSystem fs;
        private final String key;
        private final Path staging;
        private final java.io.OutputStream output;
        private final java.time.Instant modified = java.time.Instant.now();
        private boolean closed;

        WriteStream(ArchivePath path, boolean append) throws IOException {
            fs = path.fs;
            writable(fs);
            fs.checkSource();
            key = path.toAbsolutePath().normalize().toString();
            staging = Files.createTempFile(fs.source.toAbsolutePath().getParent(), "psychopath-7z-write-", ".tmp");
            output = Files.newOutputStream(staging, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            if (append) {
                ArchiveFileSystem.Entry entry = entryOrNull(path);
                if (entry != null) {
                    try (InputStream in = Archiver7.openStream(fs, entry)) {
                        in.transferTo(output);
                    }
                }
            }
        }

        @Override
        public void write(int value) throws IOException {
            output.write(value);
        }

        @Override
        public void write(byte[] data, int offset, int length) throws IOException {
            output.write(data, offset, length);
        }

        @Override
        public void flush() throws IOException {
            output.flush();
        }

        long size() throws IOException {
            return Files.size(staging);
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            IOException failure = null;
            try {
                output.close();
                long size = Files.size(staging);
                ArchiveFileSystem.Entry previous = fs.entries.get(key);
                FileTime time = FileTime.from(modified);
                java.util.List<ArchiveUpdater.Operation> operations = keep(fs, java.util.Set.of(key));
                operations.add(previous != null && previous.index() >= 0
                        ? ArchiveUpdater.replaceFile(previous.index(), key, size, time, () -> Files.newInputStream(staging))
                        : ArchiveUpdater.addFile(key, size, time, () -> Files.newInputStream(staging)));
                apply(fs, operations);
            } catch (IOException e) {
                failure = e;
            } finally {
                Files.deleteIfExists(staging);
            }
            if (failure != null) throw failure;
        }
    }

    /** Adapts the archive byte channel to {@link java.nio.channels.FileChannel}. */
    @Override
    public java.nio.channels.FileChannel newFileChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
        SeekableByteChannel channel = newByteChannel(path, options, attrs);
        return new java.nio.channels.FileChannel() {
            @Override public int read(ByteBuffer dst) throws IOException { return channel.read(dst); }
            @Override public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
                long total = 0;
                for (int i = offset; i < offset + length; i++) total += read(dsts[i]);
                return total;
            }
            @Override public int write(ByteBuffer src) throws IOException { return channel.write(src); }
            @Override public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
                long total = 0;
                for (int i = offset; i < offset + length; i++) total += write(srcs[i]);
                return total;
            }
            @Override public long position() throws IOException { return channel.position(); }
            @Override public java.nio.channels.FileChannel position(long next) throws IOException { channel.position(next); return this; }
            @Override public long size() throws IOException { return channel.size(); }
            @Override public java.nio.channels.FileChannel truncate(long size) throws IOException { channel.truncate(size); return this; }
            @Override public void force(boolean metaData) {
            }
            @Override public int read(ByteBuffer dst, long position) throws IOException {
                long current = channel.position();
                try { channel.position(position); return channel.read(dst); }
                finally { channel.position(current); }
            }
            @Override public int write(ByteBuffer src, long position) throws IOException {
                long current = channel.position();
                try { channel.position(position); return channel.write(src); }
                finally { channel.position(current); }
            }
            @Override public long transferTo(long position, long count, java.nio.channels.WritableByteChannel target) throws IOException {
                ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(count, 8192));
                int n = read(buffer, position);
                if (n <= 0) return 0;
                buffer.flip();
                target.write(buffer);
                return n;
            }
            @Override public long transferFrom(java.nio.channels.ReadableByteChannel source, long position, long count) throws IOException {
                ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(count, 8192));
                int n = source.read(buffer);
                if (n <= 0) return 0;
                buffer.flip();
                return write(buffer, position);
            }
            @Override public java.nio.MappedByteBuffer map(java.nio.channels.FileChannel.MapMode mode, long position, long size) throws IOException {
                throw new UnsupportedOperationException("Mapping archive entries is not supported");
            }
            @Override public java.nio.channels.FileLock lock(long position, long size, boolean shared) throws IOException { throw new UnsupportedOperationException(); }
            @Override public java.nio.channels.FileLock tryLock(long position, long size, boolean shared) throws IOException { throw new UnsupportedOperationException(); }
            @Override protected void implCloseChannel() throws IOException { channel.close(); }
        };
    }

    /** Sequential write channel that commits through the staged output stream. */
    private static final class WriteChannel implements SeekableByteChannel {
        private final ArchivePath path;
        private final boolean append;
        private WriteStream output;
        private long position;
        private boolean open = true;

        WriteChannel(ArchivePath path, boolean append) throws IOException {
            this.path = path;
            this.append = append;
            if (append) {
                output = new WriteStream(path, true);
                position = Files.size(output.staging);
            }
        }

        private WriteStream output() throws IOException {
            if (output == null) output = new WriteStream(path, false);
            return output;
        }

        @Override
        public int read(ByteBuffer dst) {
            throw new java.nio.channels.NonReadableChannelException();
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            if (!open) throw new ClosedChannelException();
            byte[] data = new byte[src.remaining()];
            src.get(data);
            output().write(data);
            position += data.length;
            return data.length;
        }

        @Override
        public long position() throws IOException {
            if (!open) throw new ClosedChannelException();
            return position;
        }

        @Override
        public SeekableByteChannel position(long next) throws IOException {
            if (!open) throw new ClosedChannelException();
            if (next < position) throw new IOException("Backward seek is not supported on archive write channels");
            byte[] zeros = new byte[8192];
            while (position < next) {
                int count = (int) Math.min(zeros.length, next - position);
                output().write(zeros, 0, count);
                position += count;
            }
            return this;
        }

        @Override
        public long size() throws IOException {
            if (!open) throw new ClosedChannelException();
            return output == null ? (entryOrNull(path) == null ? 0 : entryOrNull(path).size()) : output.size();
        }

        @Override
        public SeekableByteChannel truncate(long size) throws IOException {
            if (!open) throw new ClosedChannelException();
            if (size != 0) throw new IOException("Only truncation to zero is supported");
            if (output != null) output.close();
            output = new WriteStream(path, false);
            position = 0;
            return this;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() throws IOException {
            if (open) {
                open = false;
                if (output != null) output.close();
            }
        }
    }

    /** Opens a lazy extraction stream for a regular archive entry. */
    @Override
    public InputStream newInputStream(Path path, OpenOption... options) throws IOException {
        ArchivePath p = path(path);
        for (OpenOption option : options) {
            if (option == StandardOpenOption.READ) continue;
            if (option == LinkOption.NOFOLLOW_LINKS) continue;
            throw new UnsupportedOperationException("Unsupported open option: " + option);
        }
        ArchiveFileSystem.Entry e = entry(p);
        if (e.isDirectory()) throw new FileSystemException(p.toString(), null, "Is a directory");
        return p.fs.track(Archiver7.openStream(p.fs, e));
    }

    private static ArchiveFileSystem.Entry entry(ArchivePath p) throws IOException {
        p.fs.checkSource();
        String key = p.toAbsolutePath().normalize().toString();
        var e = p.fs.entries.get(key);
        if (e == null) throw new NoSuchFileException(key);
        return e;
    }

    /** Opens an output stream that commits the entry when closed. */
    @Override
    public java.io.OutputStream newOutputStream(Path path, OpenOption... options) throws IOException {
        ArchivePath p = path(path);
        boolean append = false;
        for (OpenOption option : options) {
            if (option == StandardOpenOption.WRITE || option == StandardOpenOption.CREATE
                    || option == StandardOpenOption.CREATE_NEW || option == StandardOpenOption.TRUNCATE_EXISTING)
                continue;
            if (option == StandardOpenOption.APPEND) {
                append = true;
                continue;
            }
            throw new UnsupportedOperationException("Unsupported open option: " + option);
        }
        if (append == false && java.util.Arrays.asList(options).contains(StandardOpenOption.CREATE_NEW)
                && fsEntryOrNull(p) != null) throw new java.nio.file.FileAlreadyExistsException(path.toString());
        if (entryOrNull(p) != null && entryOrNull(p).isDirectory()) throw new FileSystemException(path.toString(), null, "Is a directory");
        return new WriteStream(p, append);
    }

    private static ArchiveFileSystem.Entry entryOrNull(ArchivePath p) throws IOException {
        p.fs.checkSource();
        return p.fs.entries.get(p.toAbsolutePath().normalize().toString());
    }

    private static ArchiveFileSystem.Entry fsEntryOrNull(ArchivePath p) throws IOException {
        return entryOrNull(p);
    }

    /** Opens a read-only channel that seeks by reopening and skipping as needed. */
    @Override
    public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
        ArchivePath p = path(path);
        boolean write = options.contains(StandardOpenOption.WRITE)
                || options.contains(StandardOpenOption.APPEND);
        if (write) {
            writable(p.fs);
            boolean append = options.contains(StandardOpenOption.APPEND);
            return new WriteChannel(p, append);
        }
        for (OpenOption option : options)
            if (option != StandardOpenOption.READ) throw new ReadOnlyFileSystemException();
        var e = entry(p);
        if (e.isDirectory()) throw new FileSystemException(p.toString(), null, "Is a directory");
        return new SeekableByteChannel() {
            InputStream in;

            long pos, streamOffset;

            boolean open = true;

            private void check() throws IOException {
                if (!open) throw new ClosedChannelException();
                p.fs.checkSource();
            }

            private void seek(long target) throws IOException {
                if (in == null || target < streamOffset) {
                    if (in != null) in.close();
                    in = p.fs.track(Archiver7.openStream(p.fs, e));
                    streamOffset = 0;
                }
                while (streamOffset < target) {
                    long n = in.skip(target - streamOffset);
                    if (n == 0) {
                        if (in.read() < 0) break;
                        n = 1;
                    }
                    streamOffset += n;
                }
            }

            @Override
            public int read(ByteBuffer dst) throws IOException {
                check();
                if (!dst.hasRemaining()) return 0;
                seek(pos);
                int n;
                if (dst.hasArray()) {
                    n = in.read(dst.array(), dst.arrayOffset() + dst.position(), Math.min(dst.remaining(), 8192));
                    if (n > 0) dst.position(dst.position() + n);
                } else {
                    byte[] b = new byte[Math.min(dst.remaining(), 8192)];
                    n = in.read(b);
                    if (n > 0) dst.put(b, 0, n);
                }
                if (n > 0) {
                    pos += n;
                    streamOffset += n;
                }
                return n;
            }

            @Override
            public int write(ByteBuffer src) {
                throw new ReadOnlyBufferException();
            }

            @Override
            public long position() throws IOException {
                check();
                return pos;
            }

            @Override
            public SeekableByteChannel position(long n) throws IOException {
                check();
                if (n < 0) throw new IllegalArgumentException();
                pos = n;
                return this;
            }

            @Override
            public long size() throws IOException {
                check();
                return e.size();
            }

            @Override
            public SeekableByteChannel truncate(long size) {
                throw new ReadOnlyFileSystemException();
            }

            @Override
            public boolean isOpen() {
                return open;
            }

            @Override
            public void close() throws IOException {
                open = false;
                if (in != null) in.close();
            }
        };
    }

    /** Lists immediate children from indexed metadata, applying the supplied filter. */
    @Override
    public DirectoryStream<Path> newDirectoryStream(Path path, DirectoryStream.Filter<? super Path> filter) throws IOException {
        ArchivePath dir = path(path);
        var d = entry(dir);
        if (!d.isDirectory()) throw new NotDirectoryException(path.toString());
        List<Path> children = new ArrayList<>();
        String prefix = dir.toAbsolutePath().normalize().toString();
        if (!prefix.endsWith("/")) prefix += "/";
        for (String key : dir.fs.entries.keySet())
            if (key.startsWith(prefix)) {
                String tail = key.substring(prefix.length());
                if (!tail.isEmpty() && !tail.contains("/")) {
                    Path child = dir.fs.getPath(key);
                    if (filter.accept(child)) children.add(child);
                }
            }
        return new DirectoryStream<>() {
            boolean used, closed;

            public Iterator<Path> iterator() {
                if (used || closed) throw new IllegalStateException();
                used = true;
                return children.iterator();
            }

            public void close() {
                closed = true;
            }
        };
    }

    @Override
    public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
        ArchivePath p = path(dir);
        writable(p.fs);
        String key = p.toAbsolutePath().normalize().toString();
        if (entryOrNull(p) != null) throw new java.nio.file.FileAlreadyExistsException(dir.toString());
        java.util.List<ArchiveUpdater.Operation> operations = keep(p.fs, java.util.Set.of());
        operations.add(ArchiveUpdater.addDirectory(key, FileTime.from(java.time.Instant.now())));
        apply(p.fs, operations);
    }

    @Override
    public void delete(Path path) throws IOException {
        ArchivePath p = path(path);
        writable(p.fs);
        String key = p.toAbsolutePath().normalize().toString();
        if (entryOrNull(p) == null) throw new NoSuchFileException(key);
        java.util.Set<String> excluded = new java.util.HashSet<>();
        for (String existing : p.fs.entries.keySet())
            if (existing.equals(key) || existing.startsWith(key + "/")) excluded.add(existing);
        apply(p.fs, keep(p.fs, excluded));
    }

    @Override
    public void copy(Path source, Path target, CopyOption... options) throws IOException {
        copyOrMove(source, target, false, options);
    }

    @Override
    public void move(Path source, Path target, CopyOption... options) throws IOException {
        copyOrMove(source, target, true, options);
    }

    private static void copyOrMove(Path source, Path target, boolean move, CopyOption... options) throws IOException {
        ArchivePath from = path(source), to = path(target);
        if (from.fs != to.fs) throw new ProviderMismatchException();
        writable(from.fs);
        String fromKey = from.toAbsolutePath().normalize().toString();
        String toKey = to.toAbsolutePath().normalize().toString();
        ArchiveFileSystem.Entry original = entryOrNull(from);
        if (original == null) throw new NoSuchFileException(fromKey);
        if (entryOrNull(to) != null && !java.util.Arrays.asList(options).contains(StandardCopyOption.REPLACE_EXISTING))
            throw new java.nio.file.FileAlreadyExistsException(toKey);
        Path staging = Files.createTempFile(from.fs.source.toAbsolutePath().getParent(), "psychopath-7z-copy-", ".tmp");
        try {
            if (!original.directory()) {
                try (InputStream in = Archiver7.openStream(from.fs, original);
                        java.io.OutputStream out = Files.newOutputStream(staging, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    in.transferTo(out);
                }
            }
            java.util.Set<String> excluded = new java.util.HashSet<>();
            if (move)
                for (String existing : from.fs.entries.keySet())
                    if (existing.equals(fromKey) || existing.startsWith(fromKey + "/")) excluded.add(existing);
            excluded.add(toKey);
            java.util.List<ArchiveUpdater.Operation> operations = keep(from.fs, excluded);
            long size = original.directory() ? 0 : Files.size(staging);
            FileTime time = original.modified() == null ? FileTime.from(java.time.Instant.now()) : original.modified();
            operations.add(original.directory()
                    ? ArchiveUpdater.addDirectory(toKey, time)
                    : ArchiveUpdater.addFile(toKey, size, time, () -> Files.newInputStream(staging)));
            apply(from.fs, operations);
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    @Override
    public boolean isSameFile(Path a, Path b) throws IOException {
        return path(a).equals(path(b));
    }

    @Override
    public boolean isHidden(Path path) {
        return path.getFileName() != null && path.getFileName().toString().startsWith(".");
    }

    @Override
    public FileStore getFileStore(Path path) throws IOException {
        ArchivePath p = path(path);
        entry(p);
        return store(p.fs);
    }

    /** Allows read access only and verifies the path against the current source snapshot. */
    @Override
    public void checkAccess(Path path, AccessMode... modes) throws IOException {
        ArchivePath p = path(path);
        for (AccessMode m : modes)
            if (m != AccessMode.READ && !(m == AccessMode.WRITE && p.fs.writable)) throw new AccessDeniedException(path.toString());
        entry(p);
    }

    @Override
    public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) {
        if (type != BasicFileAttributeView.class) return null;
        ArchivePath p = path(path);
        return type.cast(new BasicFileAttributeView() {
            @Override
            public String name() {
                return "basic";
            }

            @Override
            public BasicFileAttributes readAttributes() throws IOException {
                return entry(p);
            }

            @Override
            public void setTimes(FileTime m, FileTime a, FileTime c) throws IOException {
                writable(p.fs);
                if (m == null) return;
                String key = p.toAbsolutePath().normalize().toString();
                ArchiveFileSystem.Entry entry = entryOrNull(p);
                if (entry == null) throw new NoSuchFileException(key);
                java.util.List<ArchiveUpdater.Operation> operations = keep(p.fs, java.util.Set.of(key));
                operations.add(ArchiveUpdater.replaceProperties(entry.index(), key, m));
                apply(p.fs, operations);
            }
        });
    }

    /** Reads indexed basic metadata for an entry. */
    @Override
    public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type, LinkOption... options) throws IOException {
        if (type != BasicFileAttributes.class) throw new UnsupportedOperationException();
        return type.cast(entry(path(path)));
    }

    @Override
    public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
        String[] view = attributes.split(":", 2);
        if (view.length == 2 && !view[0].equals("basic")) throw new UnsupportedOperationException(view[0]);
        String requested = view.length == 2 ? view[1] : view[0];
        var a = entry(path(path));
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("size", a.size());
        all.put("lastModifiedTime", a.lastModifiedTime());
        all.put("lastAccessTime", a.lastAccessTime());
        all.put("creationTime", a.creationTime());
        all.put("isRegularFile", a.isRegularFile());
        all.put("isDirectory", a.isDirectory());
        all.put("isSymbolicLink", false);
        all.put("isOther", false);
        all.put("fileKey", a.fileKey());
        if (requested.equals("*")) return all;
        Map<String, Object> result = new LinkedHashMap<>();
        for (String key : requested.split(",")) {
            if (!all.containsKey(key)) throw new IllegalArgumentException(key);
            result.put(key, all.get(key));
        }
        return result;
    }

    @Override
    public void setAttribute(Path path, String attribute, Object value, LinkOption... options) throws IOException {
        if (attribute.equals("lastModifiedTime") && value instanceof FileTime time) {
            getFileAttributeView(path, BasicFileAttributeView.class, options).setTimes(time, null, null);
            return;
        }
        if (attribute.equals("basic:lastModifiedTime") && value instanceof FileTime time) {
            getFileAttributeView(path, BasicFileAttributeView.class, options).setTimes(time, null, null);
            return;
        }
        throw new UnsupportedOperationException(attribute);
    }
}
