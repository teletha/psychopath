/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 */
package psychopath;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import kiss.Signal;
import net.sf.sevenzipjbinding.ArchiveFormat;
import net.sf.sevenzipjbinding.ExtractAskMode;
import net.sf.sevenzipjbinding.ExtractOperationResult;
import net.sf.sevenzipjbinding.IArchiveExtractCallback;
import net.sf.sevenzipjbinding.IInArchive;
import net.sf.sevenzipjbinding.IInStream;
import net.sf.sevenzipjbinding.ISequentialOutStream;
import net.sf.sevenzipjbinding.PropID;
import net.sf.sevenzipjbinding.ReportExtractResultIndexType;
import net.sf.sevenzipjbinding.SevenZip;
import net.sf.sevenzipjbinding.SevenZipException;

/**
 * SevenZip archive indexing, lazy entry streaming, and guarded extraction.
 * Reads support 7z, RAR, CAB, CPIO, LZH and TAR with recognized compression suffixes;
 * standalone compression files are not archives. Compressed TAR is decompressed
 * to a temporary seekable backing file whose lifecycle belongs to its mounted
 * filesystem. Streaming uses a bounded queue and reports worker failures when
 * read reaches EOF.
 */
class Archiver7 {
    private static final int CHUNK = 32 * 1024;

    /** Returns whether the source name has a supported archive suffix. */
    static boolean supports(File source) {
        String name = source.name().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(".7z") || name.endsWith(".rar") || Tarball.of(source.asJavaPath()) != null
                || readOnlyFormat(source.asJavaPath()) != null;
    }

    /** Returns the native handler for an additional read-only archive suffix. */
    private static ArchiveFormat readOnlyFormat(Path path) {
        if (path.getFileName() == null) return null;
        String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (name.endsWith(".cab")) return ArchiveFormat.CAB;
        if (name.endsWith(".cpio")) return ArchiveFormat.CPIO;
        if (name.endsWith(".lzh") || name.endsWith(".lha")) return ArchiveFormat.LZH;
        return null;
    }

    /** Opens and indexes archive metadata without extracting its contents. */
    static ArchiveFileSystem open(File source) {
        try {
            SevenZipRuntime.initialize();
            Path path = source.asJavaPath().toAbsolutePath().normalize();
            Tarball tarball = Tarball.of(path);
            ArchiveFileSystem fileSystem = new ArchiveFileSystem(path, tarball, index(path, tarball));
            ArchiveOrigins.register(fileSystem.getPath("/"), source.asJavaPath());
            return fileSystem;
        } catch (Exception e) {
            throw kiss.I.quiet(e);
        }
    }

    /**
     * Validated metadata and optional temporary backing TAR for one source snapshot.
     *
     * @param attributes source attributes captured during indexing
     * @param entries immutable canonical-path entry index
     * @param stagedTar temporary decompressed TAR, or {@code null} when not needed
     */
    record Index(BasicFileAttributes attributes, Map<String, ArchiveFileSystem.Entry> entries, Path stagedTar) {
    }

    /**
     * Reads and validates archive metadata without extracting entry contents.
     * A compressed TAR is staged as a seekable plain TAR; on failure that
     * temporary file is removed.
     *
     * @param path source archive
     * @param tarball TAR codec, or {@code null} for other native archive formats
     * @return immutable metadata snapshot and optional staging path
     * @throws IOException if the source, entries, or snapshot are invalid
     */
    static Index index(Path path, Tarball tarball) throws IOException {
        Path stagedTar = null;
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile()) throw new IOException("Archive source is not a regular file: " + path);
            if (tarball != null && tarball.compressed()) stagedTar = tarball.decompress(path);
            Path content = stagedTar == null ? path : stagedTar;
            Map<String, ArchiveFileSystem.Entry> entries = new HashMap<>();
            entries.put("/", new ArchiveFileSystem.Entry("/", -1, true, 0, attrs.lastModifiedTime(), attrs.lastAccessTime(), attrs
                    .creationTime()));
            try (SeekableByteChannel channel = Files.newByteChannel(content, StandardOpenOption.READ);
                    IInArchive archive = openArchive(path, tarball, channel)) {
                ArchiveFormat format = archive.getArchiveFormat();
                int count = archive.getNumberOfItems();
                // The native LZH handler decodes names using the host's code page.
                List<String> lzhNames = format == ArchiveFormat.LZH ? LzhNames.read(channel, count) : null;
                for (int i = 0; i < count; i++) {
                    rejectSpecial(archive, i);
                    Object p = lzhNames == null ? archive.getProperty(i, PropID.PATH) : lzhNames.get(i);
                    String name = p instanceof String ? (String) p : null;
                    boolean directory = Boolean.TRUE.equals(archive.getProperty(i, PropID.IS_FOLDER));
                    if (format == ArchiveFormat.CPIO && !directory && archive.getProperty(i, PropID.LINKS) instanceof Number links
                            && links.longValue() > 1) throw new IOException("Hard-linked CPIO entries are not supported");
                    if ((tarball != null || format == ArchiveFormat.CPIO) && name != null) {
                        // TAR and CPIO can store an explicit root and './' prefixes.
                        name = name.replace('\\', '/');
                        boolean rooted = name.startsWith("./");
                        while (name.startsWith("./")) name = name.substring(2);
                        if (directory && (name.equals(".") || rooted && name.isEmpty())) continue;
                    }
                    Path validationRoot = Path.of("/").toAbsolutePath().getRoot();
                    Path validated = safePath(validationRoot, name);
                    String relative = validationRoot.relativize(validated).toString().replace('\\', '/').replaceAll("^/+|/+$", "");
                    if (relative.isEmpty()) throw new IOException("Empty archive entry path");
                    FileTime modified = date(archive.getProperty(i, PropID.LAST_MODIFICATION_TIME), attrs.lastModifiedTime());
                    FileTime accessed = date(archive.getProperty(i, PropID.LAST_ACCESS_TIME), modified);
                    FileTime created = date(archive.getProperty(i, PropID.CREATION_TIME), modified);
                    Object rawSize = archive.getProperty(i, PropID.SIZE);
                    long size = rawSize instanceof Number ? ((Number) rawSize).longValue() : 0;
                    if (size < 0 || directory) size = 0;
                    String[] parts = relative.split("/");
                    StringBuilder key = new StringBuilder();
                    for (int n = 0; n < parts.length; n++) {
                        key.append('/').append(parts[n]);
                        String current = key.toString();
                        boolean explicit = n == parts.length - 1;
                        boolean dir = !explicit || directory;
                        ArchiveFileSystem.Entry entry = explicit
                                ? new ArchiveFileSystem.Entry(current, i, dir, size, modified, accessed, created)
                                : new ArchiveFileSystem.Entry(current, -1, true, 0, modified, accessed, created);
                        ArchiveFileSystem.Entry previous = entries.get(current);
                        if (previous != null) {
                            if (!previous.directory() || !dir || explicit && previous.index() >= 0)
                                throw new IOException("Duplicate or conflicting archive entry: " + current);
                            if (explicit || previous.index() < 0) entries.put(current, entry);
                        } else {
                            entries.put(current, entry);
                        }
                    }
                }
            }
            BasicFileAttributes now = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.size() != now.size() || !attrs.lastModifiedTime().equals(now.lastModifiedTime()) || !java.util.Objects
                    .equals(attrs.fileKey(), now.fileKey()))
                throw new IOException("Archive source changed while indexing: " + path);
            return new Index(attrs, java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(entries)), stagedTar);
        } catch (IOException | RuntimeException | Error e) {
            if (stagedTar != null) {
                try {
                    Files.deleteIfExists(stagedTar);
                } catch (IOException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            throw e;
        }
    }

    private static IInArchive openArchive(Path source, Tarball tarball, SeekableByteChannel channel) throws SevenZipException {
        return SevenZip.openInArchive(tarball == null ? readOnlyFormat(source) : ArchiveFormat.TAR, new ChannelInStream(channel));
    }

    private static FileTime date(Object value, FileTime fallback) {
        return value instanceof Date ? FileTime.from(((Date) value).toInstant()) : fallback;
    }

    /**
     * Opens a bounded, lazy extraction stream for one indexed regular file.
     *
     * @param fs mounted archive
     * @param entry indexed file entry
     * @return stream whose worker failures are surfaced on read
     * @throws IOException if the source changed or entry has no data
     */
    static InputStream openStream(ArchiveFileSystem fs, ArchiveFileSystem.Entry entry) throws IOException {
        fs.checkSource();
        if (entry.index() < 0 || entry.directory()) throw new IOException("Archive entry has no data: " + entry.path());
        return new ExtractionStream(fs, entry);
    }

    private static final class ExtractionStream extends InputStream {
        private static final Object END = new Object();

        private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(8);

        private final AtomicBoolean cancelled = new AtomicBoolean();

        private final CountDownLatch terminated = new CountDownLatch(1);

        private volatile Throwable failure;

        private volatile Thread worker;

        private byte[] current;

        private int offset;

        private boolean ended;

        ExtractionStream(ArchiveFileSystem fs, ArchiveFileSystem.Entry entry) {
            worker = new Thread(() -> {
                try {
                    fs.checkSource();
                    try (SeekableByteChannel channel = Files.newByteChannel(fs.content(), StandardOpenOption.READ);
                            IInArchive archive = openArchive(fs.source, fs.tarball, channel)) {
                        IArchiveExtractCallback callback = new IArchiveExtractCallback() {
                            @Override
                            public ISequentialOutStream getStream(int index, ExtractAskMode mode) {
                                return index == entry.index() && mode == ExtractAskMode.EXTRACT ? data -> {
                                    emit(data);
                                    return data.length;
                                } : null;
                            }

                            @Override
                            public void prepareOperation(ExtractAskMode mode) {
                            }

                            @Override
                            public void setOperationResult(ExtractOperationResult result) throws SevenZipException {
                                if (result != ExtractOperationResult.OK)
                                    throw new SevenZipException("Archive extraction failed for " + entry.path() + ": " + result);
                            }

                            @Override
                            public void reportExtractResult(ReportExtractResultIndexType type, int index, ExtractOperationResult result)
                                    throws SevenZipException {
                                if (result != ExtractOperationResult.OK)
                                    throw new SevenZipException("Archive extraction failed for " + entry.path() + ": " + result);
                            }

                            @Override
                            public void setTotal(long total) throws SevenZipException {
                                checkCancelled();
                            }

                            @Override
                            public void setCompleted(long complete) throws SevenZipException {
                                checkCancelled();
                            }

                            private void checkCancelled() throws SevenZipException {
                                if (cancelled.get() || Thread.currentThread().isInterrupted())
                                    throw new SevenZipException("Extraction cancelled");
                            }
                        };
                        archive.extract(new int[] {entry.index()}, false, callback);
                    }
                } catch (Throwable e) {
                    failure = e;
                } finally {
                    try {
                        signalEnd();
                    } finally {
                        terminated.countDown();
                    }
                }
            }, "psychopath-7z-entry-" + entry.index());
            worker.setDaemon(true);
            worker.start();
        }

        private void emit(byte[] data) throws SevenZipException {
            int start = 0;
            while (start < data.length) {
                if (cancelled.get()) throw new SevenZipException("Extraction cancelled");
                int count = Math.min(CHUNK, data.length - start);
                byte[] chunk = java.util.Arrays.copyOfRange(data, start, start + count);
                try {
                    queue.put(chunk);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new SevenZipException(e);
                }
                start += count;
            }
        }

        private void signalEnd() {
            while (!cancelled.get())
                try {
                    queue.put(END);
                    return;
                } catch (InterruptedException e) {
                    /* restore after the terminal marker is published */ Thread.interrupted();
                }
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (b == null) throw new NullPointerException();
            if (off < 0 || len < 0 || len > b.length - off) throw new IndexOutOfBoundsException();
            if (len == 0) return 0;
            if (cancelled.get()) throw new IOException("Archive extraction stream is closed");
            if (ended) return -1;
            while (current == null || offset == current.length) {
                Object item;
                try {
                    item = queue.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    close();
                    throw new IOException(e);
                }
                if (item == END) {
                    ended = true;
                    awaitWorker();
                    if (failure != null) throw new IOException("Archive extraction failed", failure);
                    return -1;
                }
                current = (byte[]) item;
                offset = 0;
            }
            int count = Math.min(len, current.length - offset);
            System.arraycopy(current, offset, b, off, count);
            offset += count;
            return count;
        }

        @Override
        public void close() throws IOException {
            if (cancelled.compareAndSet(false, true)) {
                queue.clear();
                queue.offer(END);
                Thread t = worker;
                if (t != null) {
                    t.interrupt();
                    if (Thread.currentThread() != t) awaitWorker();
                }
            }
        }

        private void awaitWorker() throws IOException {
            try {
                if (!terminated.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    throw new IOException("Archive extraction worker did not stop within 5 seconds");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for archive extraction worker", e);
            }
        }
    }

    static final class ChannelInStream implements IInStream {
        private final SeekableByteChannel channel;

        ChannelInStream(SeekableByteChannel channel) {
            this.channel = channel;
        }

        @Override
        public synchronized int read(byte[] data) throws SevenZipException {
            try {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Extraction cancelled");
                int n = channel.read(ByteBuffer.wrap(data));
                return n < 0 ? 0 : n;
            } catch (IOException e) {
                throw new SevenZipException(e);
            }
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }

        @Override
        public synchronized long seek(long offset, int origin) throws SevenZipException {
            try {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Extraction cancelled");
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
    }

    /**
     * Extracts selected entries directly to guarded destination files, without
     * temporary archive-content files; emitted events identify completed sources.
     */
    static Signal<File> unpack(File source, Directory destination, Function<Option, Option> option) {
        return new Signal<>((observer, disposer) -> {
            ArchiveFileSystem fs = null;
            try {
                fs = open(source);
                Option o = option.apply(new Option());
                Option selection = new Option();
                selection.patterns.addAll(o.patterns);
                selection.filter = o.filter;
                selection.depth = o.depth;
                Directory view = new Directory(fs.getPath("/"), true);
                Path destRoot = destination.asJavaPath().resolve(o.allocator.asJavaPath()).normalize();
                Directory destinationRoot = new Directory(destRoot, false);
                checkDirectoryChain(destRoot);
                Map<Integer, Plan> plans = new java.util.LinkedHashMap<>();
                Set<Path> targets = new HashSet<>();
                Map<Path, FileTime> directoryTimes = new HashMap<>();
                List<File> skipped = new ArrayList<>();
                List<File> selected = view.walkFile(ignored -> selection).toList();
                for (File virtual : selected) {
                    if (disposer.isDisposed()) break;
                    Path relative = view.asJavaPath().relativize(virtual.asJavaPath());
                    ArchiveFileSystem.Entry entry = fs.entries.get(virtual.asJavaPath().toString().replace('\\', '/'));
                    if (entry == null || entry.directory()) continue;
                    Path mapped = strip(relative, o.strip);
                    Path target = destRoot.resolve(mapped.toString()).normalize();
                    if (entry.index() < 0) throw new IOException("Missing archive metadata for " + virtual);
                    if (!o.canReplace(virtual.asJavaPath(), target)) {
                        skipped.add(virtual);
                        continue;
                    }
                    if (!targets.add(target.toAbsolutePath().normalize()))
                        throw new IOException("Archive entries map to the same destination: " + target);
                    checkSafeParents(destRoot, target);
                    plans.put(entry.index(), new Plan(entry, target, virtual));
                    Path sourceDirectory = relative.getParent();
                    while (sourceDirectory != null) {
                        Path directory = destRoot.resolve(strip(sourceDirectory, o.strip).toString()).normalize();
                        if (directory.equals(destRoot) || !directory.startsWith(destRoot)) break;
                        String key = "/" + sourceDirectory.toString().replace('\\', '/');
                        ArchiveFileSystem.Entry dirEntry = fs.entries.get(key);
                        if (dirEntry != null && dirEntry.directory()) directoryTimes.put(directory, dirEntry.modified());
                        sourceDirectory = sourceDirectory.getParent();
                    }
                }
                if (!disposer.isDisposed() && o.sync) {
                    destinationRoot.walkFileWithBase(sub -> sub.glob(o.patterns)).to(pair -> {
                        if (!disposer.isDisposed()) {
                            File original = view.file(pair.ⅰ.relativize(pair.ⅱ).path());
                            if (original.isAbsent()) {
                                try {
                                    checkDirectoryChain(pair.ⅱ.asJavaPath().getParent());
                                    checkSafeParents(destRoot, pair.ⅱ.asJavaPath());
                                } catch (IOException e) {
                                    throw kiss.I.quiet(e);
                                }
                                if (!disposer.isDisposed()) pair.ⅱ.delete();
                            }
                        }
                    });
                }
                if (!disposer.isDisposed() && !plans.isEmpty()) {
                    fs.checkSource();
                    int[] indices = plans.keySet().stream().mapToInt(Integer::intValue).sorted().toArray();
                    Map<Integer, Plan> byIndex = plans;
                    OutputStream[] activeOutput = new OutputStream[1];
                    IArchiveExtractCallback callback;
                    try (SeekableByteChannel channel = Files.newByteChannel(fs.content(), StandardOpenOption.READ);
                            IInArchive archive = openArchive(fs.source, fs.tarball, channel)) {
                        callback = new IArchiveExtractCallback() {
                            private OutputStream out;

                            private Plan current;

                            @Override
                            public ISequentialOutStream getStream(int index, ExtractAskMode mode) throws SevenZipException {
                                try {
                                    closeOutput(false);
                                    if (mode != ExtractAskMode.EXTRACT) return null;
                                    if (disposer.isDisposed()) return null;
                                    current = byIndex.get(index);
                                    if (current == null) return null;
                                    Path parent = current.target.getParent();
                                    if (parent != null) {
                                        Files.createDirectories(parent);
                                        checkSafeParents(destRoot, current.target);
                                    }
                                    checkSafeParents(destRoot, current.target);
                                    out = Files
                                            .newOutputStream(current.target, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
                                    activeOutput[0] = out;
                                    return data -> {
                                        try {
                                            if (disposer.isDisposed()) throw new IOException("Unpack cancelled");
                                            out.write(data);
                                            return data.length;
                                        } catch (IOException e) {
                                            throw new SevenZipException(e);
                                        }
                                    };
                                } catch (IOException e) {
                                    throw new SevenZipException(e);
                                }
                            }

                            @Override
                            public void prepareOperation(ExtractAskMode mode) {
                            }

                            @Override
                            public void setOperationResult(ExtractOperationResult result) throws SevenZipException {
                                try {
                                    closeOutput(result == ExtractOperationResult.OK);
                                    if (result != ExtractOperationResult.OK) throw new IOException("Archive extraction failed: " + result);
                                } catch (IOException e) {
                                    throw new SevenZipException(e);
                                }
                            }

                            @Override
                            public void reportExtractResult(ReportExtractResultIndexType type, int index, ExtractOperationResult result)
                                    throws SevenZipException {
                                if (result != ExtractOperationResult.OK) throw new SevenZipException("Archive extraction failed: " + result);
                            }

                            private void closeOutput(boolean successful) throws IOException {
                                if (out != null) {
                                    out.close();
                                    out = null;
                                    activeOutput[0] = null;
                                    if (successful && current != null && current.entry.modified() != null)
                                        Files.setLastModifiedTime(current.target, current.entry.modified());
                                    if (successful && current != null && !disposer.isDisposed()) observer.accept(current.source);
                                }
                            }

                            @Override
                            public void setTotal(long total) throws SevenZipException {
                                if (disposer.isDisposed()) throw new SevenZipException("Unpack cancelled");
                            }

                            @Override
                            public void setCompleted(long completed) throws SevenZipException {
                                if (disposer.isDisposed()) throw new SevenZipException("Unpack cancelled");
                            }
                        };
                        try {
                            archive.extract(indices, false, callback);
                        } finally {
                            if (activeOutput[0] != null) activeOutput[0].close();
                        }
                    }
                    directoryTimes.entrySet()
                            .stream()
                            .sorted((a, b) -> Integer.compare(b.getKey().getNameCount(), a.getKey().getNameCount()))
                            .forEach(entry -> {
                                if (!disposer.isDisposed() && Files.isDirectory(entry.getKey(), LinkOption.NOFOLLOW_LINKS)) {
                                    try {
                                        checkSafeParents(destRoot, entry.getKey());
                                        if (entry.getValue() != null) Files.setLastModifiedTime(entry.getKey(), entry.getValue());
                                    } catch (IOException e) {
                                        throw kiss.I.quiet(e);
                                    }
                                }
                            });
                }
                for (File file : skipped) {
                    if (disposer.isDisposed()) break;
                    observer.accept(file);
                }
                observer.complete();
            } catch (Throwable e) {
                observer.error(e);
            }
             // The filesystem owns no native handle; emitted source paths remain usable.
            return disposer;
        });
    }

    private record Plan(ArchiveFileSystem.Entry entry, Path target, File source) {
    }

    /** Removes the requested number of leading path components, clamped at zero. */
    private static Path strip(Path relative, int strip) {
        int remove = Math.max(0, strip);
        if (relative.getNameCount() <= remove) return Path.of("");
        return relative.subpath(remove, relative.getNameCount());
    }

    /** Ensures a destination's parent remains beneath the root and has safe directory ancestors. */
    private static void checkSafeParents(Path root, Path target) throws IOException {
        Path normalizedTarget = target.toAbsolutePath().normalize();
        Path parent = normalizedTarget.getParent();
        Path normalizedRoot = root.toAbsolutePath().normalize();
        if (parent == null || !parent.startsWith(normalizedRoot)) throw new IOException("Destination escapes root: " + target);
        checkDirectoryChain(parent);
    }

    /** Rejects symlinks, reparse points, and non-directory components in a destination chain. */
    private static void checkDirectoryChain(Path directory) throws IOException {
        Path absolute = directory.toAbsolutePath().normalize();
        Path cursor = absolute.getRoot();
        if (cursor == null) throw new IOException("Destination has no filesystem root: " + directory);
        for (Path part : cursor.relativize(absolute)) {
            cursor = cursor.resolve(part);
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attrs = Files.readAttributes(cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || attrs.isOther() || !attrs.isDirectory())
                    throw new IOException("Unsafe destination directory: " + cursor);
                try {
                    Object windowsAttrs = Files.getAttribute(cursor, "dos:attributes", LinkOption.NOFOLLOW_LINKS);
                    if (windowsAttrs instanceof Number && ((((Number) windowsAttrs).intValue() & 0x400) != 0))
                        throw new IOException("Reparse destination directory: " + cursor);
                } catch (UnsupportedOperationException | IllegalArgumentException ignored) {
                }
            }
        }
    }

    /**
     * Validates an archive entry name and resolves it beneath the supplied root.
     *
     * @param root extraction root
     * @param name untrusted archive entry path
     * @return normalized resolved path
     * @throws IOException if the name is empty, unsafe, or escapes the root
     */
    static Path safePath(Path root, String name) throws IOException {
        if (name == null || name.isEmpty()) throw new IOException("Empty archive entry path");
        String normalized = name.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:.*") || normalized.indexOf(':') >= 0)
            throw new IOException("Unsafe archive entry path: " + name);
        Path relative = Path.of(normalized);
        if (relative.toString().isEmpty() || relative.toString().equals(".") || relative.isAbsolute())
            throw new IOException("Unsafe archive entry path: " + name);
        for (Path part : relative) {
            String segment = part.toString();
            if (segment.equals("..") || segment.equals(".") || segment.endsWith(".") || segment.endsWith(" ") || segment
                    .matches("(?i)^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?$"))
                throw new IOException("Unsafe archive entry path: " + name);
        }
        Path resolved = root.resolve(relative).normalize();
        if (!resolved.startsWith(root.normalize())) throw new IOException("Unsafe archive entry path: " + name);
        return resolved;
    }

    /** Rejects symbolic links, hard links, reparse points, and special file types. */
    private static void rejectSpecial(IInArchive archive, int index) throws IOException {
        for (PropID property : new PropID[] {PropID.SYM_LINK, PropID.HARD_LINK, PropID.NT_REPARSE, PropID.POSIX_ATTRIB,
                PropID.ATTRIBUTES}) {
            Object value = archive.getProperty(index, property);
            if (value == null) continue;
            if (property == PropID.SYM_LINK || property == PropID.HARD_LINK || property == PropID.NT_REPARSE) {
                if (present(value)) throw new IOException("Link archive entries are not supported");
            } else if (property == PropID.POSIX_ATTRIB && value instanceof Number) {
                long type = ((Number) value).longValue() & 0xF000;
                if (type != 0 && type != 0x8000 && type != 0x4000) throw new IOException("Special archive entries are not supported");
            } else if (property == PropID.ATTRIBUTES && value instanceof Number) {
                long attributes = ((Number) value).longValue();
                if ((attributes & 0x400) != 0) throw new IOException("Reparse archive entries are not supported");
                long type = (attributes >>> 16) & 0xF000;
                if (type != 0 && type != 0x8000 && type != 0x4000) throw new IOException("Special archive entries are not supported");
            }
        }
    }

    /** Returns whether a native property value represents a nonempty flag or target. */
    private static boolean present(Object value) {
        return !(value == null || Boolean.FALSE.equals(value) || value instanceof Number && ((Number) value)
                .longValue() == 0 || value instanceof String && ((String) value)
                        .isEmpty() || value instanceof byte[] && ((byte[]) value).length == 0);
    }
}
