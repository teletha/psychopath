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
import java.lang.ref.Cleaner;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;

/**
 * Lazily mounted archive metadata filesystem. Compressed TAR archives have a
 * temporary seekable backing TAR, removed on close (and best-effort reclaimed
 * if an abandoned mount is collected); other formats use the original file.
 * Writable archives are published by their writer through staging files and
 * replacement moves.
 * Source checks detect ordinary changes, not edits that
 * preserve size, modification time, and file key. Tracked streams are closed on
 * filesystem close.
 */
final class ArchiveFileSystem extends FileSystem {
    private static final Cleaner CLEANER = Cleaner.create();

    final Path source;

    final Tarball tarball;

    private final StagedTar staging;

    private final Cleaner.Cleanable cleanable;

    volatile BasicFileAttributes sourceAttributes;

    volatile Map<String, Entry> entries;

    final boolean writable;

    private final Set<InputStream> streams = Collections.synchronizedSet(new HashSet<>());

    private volatile boolean open = true;

    private final ArchiveFileSystemProvider provider;

    private final String id = UUID.randomUUID().toString();

    /**
     * Creates and registers a mount from an already validated metadata index.
     *
     * @param source original archive path
     * @param tarball TAR codec, or {@code null} for other native archive formats
     * @param index indexed source snapshot and optional staged TAR
     */
    ArchiveFileSystem(Path source, Tarball tarball, Archiver7.Index index) {
        this.source = source;
        this.tarball = tarball;
        this.sourceAttributes = index.attributes();
        this.entries = index.entries();
        this.staging = index.stagedTar() == null ? null : new StagedTar(index.stagedTar());
        this.cleanable = staging == null ? null : CLEANER.register(this, staging);
        String name = source.getFileName() == null ? "" : source.getFileName().toString();
        this.writable = tarball == null ? name.toLowerCase(java.util.Locale.ROOT).endsWith(".7z") : tarball.writable();
        this.provider = ArchiveFileSystemProvider.instance();
        provider.register(this);
    }

    /** Returns the seekable archive content used for indexing and extraction. */
    Path content() {
        return staging == null ? source : staging.path;
    }

    /** Removes the backing TAR even if the caller abandons an open mount. */
    private static final class StagedTar implements Runnable {
        private volatile Path path;

        /** Registers a temporary backing TAR for cleaner fallback cleanup. */
        StagedTar(Path path) {
            this.path = path;
        }

        @Override
        public void run() {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
                // Best effort when reclaiming an abandoned mount.
            }
        }
    }

    /**
     * Indexed archive metadata. Paths use canonical '/' separators; index -1
     * denotes an implicit directory or the root and has no content stream.
     */
    record Entry(String path, int index, boolean directory, long size, FileTime modified, FileTime accessed, FileTime created)
            implements BasicFileAttributes {
        /**
         * @param path canonical archive path with a leading slash
         * @param index native archive item index, or {@code -1} for implicit/root entries
         * @param directory whether this entry is a directory
         * @param size uncompressed content size
         * @param modified last-modified time
         * @param accessed last-access time
         * @param created creation time
         */
        Entry {
        }

        @Override
        public boolean isRegularFile() {
            return !directory;
        }

        @Override
        public boolean isDirectory() {
            return directory;
        }

        @Override
        public boolean isSymbolicLink() {
            return false;
        }

        @Override
        public boolean isOther() {
            return false;
        }

        public long size() {
            return size;
        }

        @Override
        public FileTime lastModifiedTime() {
            return modified;
        }

        @Override
        public FileTime lastAccessTime() {
            return accessed;
        }

        @Override
        public FileTime creationTime() {
            return created;
        }

        @Override
        public Object fileKey() {
            return path;
        }
    }

    /** Throws if this mount has been closed. */
    void ensureOpen() {
        if (!open) throw new ClosedFileSystemException();
    }

    /** Checks mount state and the source snapshot; this is not a content hash. */
    void checkSource() throws IOException {
        ensureOpen();
        BasicFileAttributes now = java.nio.file.Files.readAttributes(source, BasicFileAttributes.class);
        if (sourceAttributes.size() != now.size() || !sourceAttributes.lastModifiedTime().equals(now.lastModifiedTime()) || !Objects
                .equals(sourceAttributes.fileKey(), now.fileKey()))
            throw new java.nio.file.FileSystemException(source.toString(), null, "Archive source changed");
    }

    /** Tracks a content stream so closing this filesystem cancels/closes it. */
    InputStream track(InputStream input) {
        InputStream tracked = new java.io.FilterInputStream(input) {
            private volatile boolean closed;

            @Override
            public synchronized void close() throws IOException {
                if (!closed) {
                    closed = true;
                    streams.remove(this);
                    super.close();
                }
            }
        };
        streams.add(tracked);
        if (!open) {
            try {
                tracked.close();
            } catch (IOException ignored) {
            }
            ensureOpen();
        }
        return tracked;
    }

    /** Returns the unique identifier used to associate paths with this mount. */
    String id() {
        return id;
    }

    /**
     * Closes active content readers without closing this filesystem.
     *
     * @throws IOException if a reader fails to close
     */
    void cancelReaders() throws IOException {
        List<InputStream> active;
        synchronized (streams) {
            active = List.copyOf(streams);
            streams.clear();
        }
        IOException failure = null;
        for (InputStream stream : active) {
            try {
                stream.close();
            } catch (IOException e) {
                failure = e;
            }
        }
        if (failure != null) throw failure;
    }

    /**
     * Re-indexes this mount after the source archive has been rewritten and
     * removes the prior staged TAR after swapping in the new snapshot.
     *
     * <p>If re-indexing fails, the current metadata and staged TAR remain in
     * place. If deleting the old staging file fails after the swap, the new
     * snapshot is already active even though this method throws.</p>
     *
     * @throws IOException if re-indexing or old staging cleanup fails
     */
    void refresh() throws IOException {
        Archiver7.Index fresh = Archiver7.index(source, tarball);
        Path previous = null;
        if (staging != null) {
            previous = staging.path;
            staging.path = fresh.stagedTar();
        }
        entries = fresh.entries();
        sourceAttributes = fresh.attributes();
        if (previous != null) Files.deleteIfExists(previous);
    }

    @Override
    public ArchiveFileSystemProvider provider() {
        return provider;
    }

    @Override
    public synchronized void close() throws IOException {
        if (open) {
            open = false;
            try {
                cancelReaders();
            } finally {
                provider.unregister(this);
                if (cleanable != null) {
                    // Report explicit close failures; the cleaner also attempts deletion.
                    try {
                        Files.deleteIfExists(staging.path);
                    } finally {
                        cleanable.clean();
                    }
                }
            }
        }
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public boolean isReadOnly() {
        return !writable;
    }

    @Override
    public String getSeparator() {
        return "/";
    }

    @Override
    public Iterable<Path> getRootDirectories() {
        return List.of(getPath("/"));
    }

    @Override
    public Iterable<java.nio.file.FileStore> getFileStores() {
        return List.of(provider.store(this));
    }

    @Override
    public Set<String> supportedFileAttributeViews() {
        return Set.of("basic");
    }

    @Override
    public ArchivePath getPath(String first, String... more) {
        StringJoiner join = new StringJoiner("/");
        join.add(first);
        for (String part : more)
            join.add(part);
        return new ArchivePath(this, join.toString());
    }

    @Override
    public java.nio.file.PathMatcher getPathMatcher(String syntaxAndPattern) {
        int colon = syntaxAndPattern.indexOf(':');
        if (colon < 0) throw new IllegalArgumentException(syntaxAndPattern);
        String syntax = syntaxAndPattern.substring(0, colon), pattern = syntaxAndPattern.substring(colon + 1);
        if (syntax.equals("regex")) {
            var regex = java.util.regex.Pattern.compile(pattern);
            return path -> regex.matcher(path.toString()).matches();
        }
        if (!syntax.equals("glob")) throw new UnsupportedOperationException(syntax);
        String regex = globRegex(pattern);
        var compiled = java.util.regex.Pattern.compile(regex);
        return path -> compiled.matcher(path.toString()).matches();
    }

    private static String globRegex(String glob) {
        StringBuilder out = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            switch (c) {
            case '\\' -> {
                if (++i >= glob.length()) throw new IllegalArgumentException("Trailing escape");
                out.append(java.util.regex.Pattern.quote(String.valueOf(glob.charAt(i))));
            }
            case '*' -> {
                if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                    i++;
                    out.append(".*");
                } else
                    out.append("[^/]*");
            }
            case '?' -> out.append("[^/]");
            case '[' -> {
                int end = glob.indexOf(']', i + 1);
                if (end < 0) throw new IllegalArgumentException("Unclosed character class");
                String cls = glob.substring(i + 1, end);
                if (cls.isEmpty()) throw new IllegalArgumentException("Empty character class");
                if (cls.charAt(0) == '!') cls = "^" + cls.substring(1);
                out.append("(?=[^/])[").append(cls.replace("\\", "\\\\")).append(']');
                i = end;
            }
            case '{' -> {
                int end = glob.indexOf('}', i + 1);
                if (end < 0) throw new IllegalArgumentException("Unclosed group");
                String[] alternatives = glob.substring(i + 1, end).split(",", -1);
                if (alternatives.length < 2) throw new IllegalArgumentException("Invalid group");
                out.append("(?:");
                for (int a = 0; a < alternatives.length; a++) {
                    if (a > 0) out.append('|');
                    String alt = globRegex(alternatives[a]);
                    out.append(alt.substring(1, alt.length() - 1));
                }
                out.append(')');
                i = end;
            }
            default -> {
                if (".()|+$^{}".indexOf(c) >= 0) out.append('\\');
                out.append(c);
            }
            }
        }
        return out.append('$').toString();
    }

    @Override
    public java.nio.file.WatchService newWatchService() {
        throw new UnsupportedOperationException();
    }

    @Override
    public UserPrincipalLookupService getUserPrincipalLookupService() {
        throw new UnsupportedOperationException();
    }
}
