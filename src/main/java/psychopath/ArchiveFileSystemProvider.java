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
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.ProviderMismatchException;
import java.nio.file.ReadOnlyFileSystemException;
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

    private ArchivePath path(Path p) {
        if (!(p instanceof ArchivePath a)) throw new ProviderMismatchException();
        a.fs.ensureOpen();
        return a;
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

    private ArchiveFileSystem.Entry entry(ArchivePath p) throws IOException {
        p.fs.checkSource();
        String key = p.toAbsolutePath().normalize().toString();
        var e = p.fs.entries.get(key);
        if (e == null) throw new NoSuchFileException(key);
        return e;
    }

    /** Opens a read-only channel that seeks by reopening and skipping as needed. */
    @Override
    public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
        ArchivePath p = path(path);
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
    public void createDirectory(Path dir, FileAttribute<?>... attrs) {
        throw new ReadOnlyFileSystemException();
    }

    @Override
    public void delete(Path path) {
        throw new ReadOnlyFileSystemException();
    }

    @Override
    public void copy(Path source, Path target, CopyOption... options) {
        throw new ReadOnlyFileSystemException();
    }

    @Override
    public void move(Path source, Path target, CopyOption... options) {
        throw new ReadOnlyFileSystemException();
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
            if (m != AccessMode.READ) throw new AccessDeniedException(path.toString());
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
            public void setTimes(FileTime m, FileTime a, FileTime c) {
                throw new ReadOnlyFileSystemException();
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
    public void setAttribute(Path path, String attribute, Object value, LinkOption... options) {
        throw new ReadOnlyFileSystemException();
    }
}
