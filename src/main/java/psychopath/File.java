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

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOError;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.WatchEvent;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.spi.FileSystemProvider;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import kiss.I;
import kiss.Signal;
import kiss.WiseConsumer;
import kiss.Ⅱ;

public class File extends Location<File> {

    private static final long serialVersionUID = -4975215112975879767L;

    /**
     * Creates a file location backed by the supplied NIO path.
     *
     * @param path filesystem path represented by this location
     */
    File(Path path) {
        super(Objects.requireNonNull(path));
    }

    /**
     * Creates a folder view of this archive's contents.
     *
     * @return a folder containing the archive entries
     */
    public Folder asArchive() {
        return Locator.folder().add(asArchiveDirectory());
    }

    /**
     * Open this file as an archive directory. ZIP archives use the installed ZIP file-system
     * provider. 7z, RAR, TAR, CAB, CPIO and LZH use the native archive provider.
     * RAR, CAB, CPIO and LZH views are read-only. Compressed TAR needs a temporary
     * TAR backing file; individual entries are not unpacked when opening a view.
     * The backing file is removed when the mounted filesystem is closed. Standalone
     * compressed files such as {@code report.gz} are not treated as archives.
     *
     * @return the archive root directory
     * @throws java.io.UncheckedIOException if opening or indexing the archive fails
     * @throws java.nio.file.FileSystemNotFoundException if no installed provider accepts the file
     */
    public Directory asArchiveDirectory() {
        Path root = detectFileSystetm(this);
        ArchiveOrigins.register(root, path);
        return new Directory(root, true);
    }

    /**
     * <p>
     * Whether entries can be added to, renamed inside or removed from this archive.
     * </p>
     * <p>
     * The ZIP family is written through the JDK's own provider; 7z and an uncompressed TAR through the
     * native writer, which re-packs a compressed TAR where its codec allows it. The browse-only views
     * (RAR, CAB, CPIO, LZH) hold still. The archive is not opened, so an absent file answers
     * {@code false}.
     * </p>
     *
     * @return
     */
    public boolean archiveWritable() {
        Path name = path.getFileName();
        if (name == null || !isPresent()) {
            return false;
        }
        Tarball codec = Tarball.of(path);
        if (codec != null) {
            return codec.writable();
        }
        if (Archiver7.readOnlyFormat(path) != null) {
            return false;
        }

        return !name.toString().toLowerCase(java.util.Locale.ROOT).endsWith(".rar");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Signal<Location> children() {
        return I.signal();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Signal<Location> descendant() {
        return I.signal();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public File create() {
        if (Files.notExists(path)) {
            try {
                parent().create();
                Files.createFile(path);
            } catch (IOException e) {
                throw I.quiet(e);
            }
        }
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Signal<Location> observeDeleting(Function<Option, Option> option) {
        return new Signal<>((observer, disposer) -> {
            try {
                if (!disposer.isDisposed()) {
                    observer.accept(this);
                    Files.deleteIfExists(path);
                }
                observer.complete();
            } catch (IOException e) {
                observer.error(e);
            }
            return disposer;
        });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Signal<Location> observeCopyingTo(Directory destination, Function<Option, Option> option) {
        File target = path.getFileSystem() instanceof ArchiveFileSystem
                ? destination.file(name())
                : destination.directory(option.apply(new Option()).allocator).file(name());
        return observeCopyingTo(target, option);
    }

    /**
     * <p>
     * Copy this {@link File} to the output {@link File} with its attributes.
     * </p>
     * <p>
     * If the output file already exists, it will be replaced by input file unconditionaly. The
     * exact file attributes that are copied is platform and file system dependent and therefore
     * unspecified. Minimally, the last-modified-time is copied to the output file if supported by
     * both the input and output file store. Copying of file timestamps may result in precision
     * loss.
     * </p>
     * <p>
     * Copying a file is not an atomic operation. If an {@link IOException} is thrown then it
     * possible that the output file is incomplete or some of its file attributes have not been
     * copied from the input file.
     * </p>
     *
     * @param destination An output {@link Directory}.
     */
    public Signal<Location> observeCopyingTo(File destination) {
        return observeCopyingTo(destination, Function.identity());
    }

    /**
     * <p>
     * Copy this {@link File} to the output {@link File} with its attributes.
     * </p>
     * <p>
     * If the output file already exists, it will be replaced by input file unconditionaly. The
     * exact file attributes that are copied is platform and file system dependent and therefore
     * unspecified. Minimally, the last-modified-time is copied to the output file if supported by
     * both the input and output file store. Copying of file timestamps may result in precision
     * loss.
     * </p>
     * <p>
     * Copying a file is not an atomic operation. If an {@link IOException} is thrown then it
     * possible that the output file is incomplete or some of its file attributes have not been
     * copied from the input file.
     * </p>
     *
     * @param destination An output {@link Directory}.
     */
    public Signal<Location> observeCopyingTo(File destination, Function<Option, Option> option) {
        Option o = option.apply(new Option());

        return new Signal<>((observer, disposer) -> {
            try {
                if (isPresent() && !disposer.isDisposed() && o.canReplace(path, destination.path)) {
                    observer.accept(this);

                    destination.parent().create();
                    Files.copy(path, destination.path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                }
                observer.complete();
            } catch (Exception e) {
                observer.error(e);
            }
            return disposer;
        });
    }

    /**
     * <p>
     * Copy this {@link File} to the output {@link File} with its attributes.
     * </p>
     * <p>
     * If the output file already exists, it will be replaced by input file unconditionaly. The
     * exact file attributes that are copied is platform and file system dependent and therefore
     * unspecified. Minimally, the last-modified-time is copied to the output file if supported by
     * both the input and output file store. Copying of file timestamps may result in precision
     * loss.
     * </p>
     * <p>
     * Copying a file is not an atomic operation. If an {@link IOException} is thrown then it
     * possible that the output file is incomplete or some of its file attributes have not been
     * copied from the input file.
     * </p>
     *
     * @param destination An output {@link Directory}.
     */
    public File copyTo(File destination) {
        return copyTo(destination, Function.identity());
    }

    /**
     * <p>
     * Copy this {@link File} to the output {@link File} with its attributes.
     * </p>
     * <p>
     * If the output file already exists, it will be replaced by input file unconditionaly. The
     * exact file attributes that are copied is platform and file system dependent and therefore
     * unspecified. Minimally, the last-modified-time is copied to the output file if supported by
     * both the input and output file store. Copying of file timestamps may result in precision
     * loss.
     * </p>
     * <p>
     * Copying a file is not an atomic operation. If an {@link IOException} is thrown then it
     * possible that the output file is incomplete or some of its file attributes have not been
     * copied from the input file.
     * </p>
     *
     * @param destination An output {@link Directory}.
     */
    public File copyTo(File destination, Function<Option, Option> option) {
        observeCopyingTo(destination, option).to(I.NoOP);
        return destination;
    }

    /**
     * Copies all bytes from a file to an output stream.
     * <p>
     * If an I/O error occurs reading from the file or writing to the output stream, then it may do
     * so after some bytes have been read or written. Consequently the output stream may be in an
     * inconsistent state. It is strongly recommended that the output stream be promptly closed if
     * an I/O error occurs.
     * <p>
     * This method may block indefinitely writing to the output stream (or reading from the file).
     * The behavior for the case that the output stream is <i>asynchronously closed</i> or the
     * thread interrupted during the copy is highly output stream and file system provider specific
     * and therefore not specified.
     * <p>
     * Note that if the given output stream is {@link java.io.Flushable} then its
     * {@link java.io.Flushable#flush flush} method may need to invoked after this method completes
     * so as to flush any buffered output.
     *
     * @param destination the output stream to write to.
     * @return the number of bytes read or written
     */
    public long copyTo(OutputStream destination) {
        try (OutputStream out = destination) {
            return Files.copy(path, out);
        } catch (IOException e) {
            throw I.quiet(e);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Signal<Location> observeMovingTo(Directory destination, Function<Option, Option> option) {
        File target = path.getFileSystem() instanceof ArchiveFileSystem
                ? destination.file(name())
                : destination.directory(option.apply(new Option()).allocator).file(name());
        return observeMovingTo(target, option);
    }

    /**
     * <p>
     * Move this {@link File} to an output {@link File} with its attributes.
     * </p>
     * <p>
     * If the output file already exists, it will be replaced by input file unconditionaly. The
     * exact file attributes that are copied is platform and file system dependent and therefore
     * unspecified. Minimally, the last-modified-time is copied to the output file if supported by
     * both the input and output file store. Copying of file timestamps may result in precision
     * loss.
     * </p>
     * <p>
     * Moving a file is an atomic operation.
     * </p>
     *
     * @param destination An output {@link Path} object which can be file or directory.
     * A read-only archive entry rejects the move before any destination side effects.
     */
    public Signal<Location> observeMovingTo(File destination) {
        return observeMovingTo(destination, Function.identity());
    }

    /**
     * <p>
     * Move this {@link File} to an output {@link File} with its attributes.
     * </p>
     * <p>
     * If the output file already exists, it will be replaced by input file unconditionaly. The
     * exact file attributes that are copied is platform and file system dependent and therefore
     * unspecified. Minimally, the last-modified-time is copied to the output file if supported by
     * both the input and output file store. Copying of file timestamps may result in precision
     * loss.
     * </p>
     * <p>
     * Moving a file is an atomic operation.
     * </p>
     *
     * @param destination An output {@link Path} object which can be file or directory.
     */
    public Signal<Location> observeMovingTo(File destination, Function<Option, Option> option) {
        Option o = option.apply(new Option());

        return new Signal<>((observer, disposer) -> {
            try {
                if (path.getFileSystem() instanceof ArchiveFileSystem fs && fs.isReadOnly()) {
                    throw new java.nio.file.ReadOnlyFileSystemException();
                }
                if (isPresent() && !disposer.isDisposed() && o.canReplace(path, destination.path)) {
                    observer.accept(this);

                    destination.parent().create();
                    Files.move(path, destination.path, StandardCopyOption.REPLACE_EXISTING);
                }
                observer.complete();
            } catch (Exception e) {
                observer.error(e);
            }
            return disposer;
        });
    }

    /**
     * <p>
     * Move this {@link File} to an output {@link File} with its attributes.
     * </p>
     * <p>
     * If the output file already exists, it will be replaced by input file unconditionaly. The
     * exact file attributes that are copied is platform and file system dependent and therefore
     * unspecified. Minimally, the last-modified-time is copied to the output file if supported by
     * both the input and output file store. Copying of file timestamps may result in precision
     * loss.
     * </p>
     * <p>
     * Moving a file is an atomic operation.
     * </p>
     *
     * @param destination An output {@link Path} object which can be file or directory.
     */
    public File moveTo(File destination) {
        return moveTo(destination, Function.identity());
    }

    /**
     * <p>
     * Move this {@link File} to an output {@link File} with its attributes.
     * </p>
     * <p>
     * If the output file already exists, it will be replaced by input file unconditionaly. The
     * exact file attributes that are copied is platform and file system dependent and therefore
     * unspecified. Minimally, the last-modified-time is copied to the output file if supported by
     * both the input and output file store. Copying of file timestamps may result in precision
     * loss.
     * </p>
     * <p>
     * Moving a file is an atomic operation.
     * </p>
     *
     * @param destination An output {@link Path} object which can be file or directory.
     */
    public File moveTo(File destination, Function<Option, Option> option) {
        observeMovingTo(destination, option).to(I.NoOP);

        return destination;
    }

    /**
     * Packs this file into an archive. ZIP/JAR use the installed ZIP provider;
     * 7z and supported TAR formats use the native archive writer. TAR compression
     * is selected from compound suffixes such as {@code .tar.gz}; standalone
     * compressor suffixes do not trigger transparent compression. This method
     * delegates selection and emission behavior to the corresponding folder operation.
     *
     * @param destination the archive file to create or replace
     * @param option options controlling selection and archive entry paths
     * @return a signal emitting the locations operated on while packing
     */
    @Override
    public Signal<Location> observePackingTo(File destination, Function<Option, Option> option) {
        return Locator.folder().add(this, option).observePackingTo(destination);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Signal<Ⅱ<Directory, File>> walkFileWithBase(Function<Option, Option> option) {
        Option o = option.apply(new Option());

        if (o.patterns.isEmpty() || Locator.file(path.getFileName()).match(o.patterns)) {
            return I.signal(I.pair(parent(), this));
        } else {
            return I.signal();
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Signal<Ⅱ<Directory, Directory>> walkDirectoryWithBase(Function<Option, Option> option) {
        return I.signal();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Signal<WatchEvent<Location>> observe() {
        return parent().observe(name());
    }

    /**
     * Unpack archive file to the same directory that this {@link File} exists.
     *
     * @param patterns A list of glob patterns to accept file by its name.
     * @return An unpacked directory.
     */
    public final Directory unpack(String... patterns) {
        return unpackTo(absolutize().parent().directory(base()), patterns);
    }

    /**
     * Unpack archive file to the same directory that this {@link File} exists.
     *
     * @param option A list of options.
     * @return An unpacked directory.
     */
    public final Directory unpack(Function<Option, Option> option) {
        return unpackTo(absolutize().parent().directory(base()), option);
    }

    /**
     * Unpack archive file to the destination {@link Directory}.
     *
     * @param destination A destination {@link Directory}.
     * @param patterns A list of glob patterns to accept file by its name.
     * @return A destination {@link Directory}.
     */
    public final Directory unpackTo(Directory destination, String... patterns) {
        return unpackTo(destination, Option.of(patterns));
    }

    /**
     * Unpack archive file to the destination {@link Directory}.
     *
     * @param destination A destination {@link Directory}.
     * @param option A operation {@link Option}.
     * @return A destination {@link Directory}.
     */
    public final Directory unpackTo(Directory destination, Function<Option, Option> option) {
        observeUnpackingTo(destination, option).to(I.NoOP, e -> {
            e.printStackTrace();
        }, () -> {

        });

        return destination;
    }

    /**
     * Unpack archive file to the same directory that this {@link File} exists.
     *
     * @param patterns A list of glob patterns to accept file by its name.
     * @return An unpacked directory.
     */
    public final Directory unpackToTemporary(String... patterns) {
        return unpackTo(Locator.temporaryDirectory(), patterns);
    }

    /**
     * Unpack archive file to the same directory that this {@link File} exists.
     *
     * @param option A list of options.
     * @return An unpacked directory.
     */
    public final Directory unpackToTemporary(Function<Option, Option> option) {
        return unpackTo(Locator.temporaryDirectory(), option);
    }

    /**
     * Build a stream that unpacks archive entries to the destination {@link Directory}. For
     * archives handled by the native provider, selected entries are copied directly from the archive; other
     * formats retain the existing archive-directory copy route. The supplied options control
     * selection and destination behavior. The stream emits each operated source {@link File};
     * failures are signaled through the returned {@link Signal}.
     *
     * @param destination A destination {@link Directory}.
     * @param patterns A list of glob patterns to accept file by its name.
     * @return A event stream which emits operated {@link File}s.
     */
    public final Signal<File> observeUnpackingTo(Directory destination, String... patterns) {
        return observeUnpackingTo(destination, Option.of(patterns));
    }

    /**
     * Build stream that unpack archive file to the destination {@link Directory}.
     *
     * @param destination A destination {@link Directory}.
     * @param option A operation {@link Option}.
     * @return A event stream which emits operated {@link File}s.
     */
    public final Signal<File> observeUnpackingTo(Directory destination, Function<Option, Option> option) {
        if (Archiver7.supports(this)) {
            return Archiver7.unpack(this, destination, option);
        }
        return asArchive().observeCopyingTo(destination, option).as(File.class);
    }

    /**
     * Build stream that unpack archive file to the destination {@link Directory}.
     *
     * @param destination A destination {@link Directory}.
     * @param patterns A list of glob patterns to accept file by its name.
     * @return A event stream which emits operated {@link File}s.
     */
    public final Signal<Progress> trackUnpackingTo(Directory destination, String... patterns) {
        return trackUnpackingTo(destination, Option.of(patterns));
    }

    /**
     * Build stream that unpack archive file to the destination {@link Directory}.
     *
     * @param destination A destination {@link Directory}.
     * @param patterns A list of glob patterns to accept file by its name.
     * @return A event stream which emits operated {@link File}s.
     */
    public final Signal<Progress> trackUnpackingTo(Directory destination, Collection<String> patterns) {
        return trackUnpackingTo(destination, patterns.toArray(new String[patterns.size()]));
    }

    /**
     * Build stream that unpack archive file to the destination {@link Directory}.
     *
     * @param destination A destination {@link Directory}.
     * @param option A operation {@link Option}.
     * @return A event stream which emits operated {@link File}s.
     */
    public final Signal<Progress> trackUnpackingTo(Directory destination, Function<Option, Option> option) {
        return observeUnpackingTo(destination, option).map(() -> initProgress(option), Progress::update);
    }

    /**
     * Initialize the tracking model.
     *
     * @param option
     * @return
     */
    private Progress initProgress(Function<Option, Option> option) {
        long[] values = new long[2];

        asArchive().walkFile(option).to(file -> {
            values[0]++;
            values[1] += file.size();
        });

        return new Progress((int) values[0], values[1]);
    }

    /**
     * Opens a file, returning an input stream to read from the file. The stream will not be
     * buffered, and is not required to support the {@link InputStream#mark mark} or
     * {@link InputStream#reset reset} methods. The stream will be safe for access by multiple
     * concurrent threads. Reading commences at the beginning of the file. Whether the returned
     * stream is <i>asynchronously closeable</i> and/or <i>interruptible</i> is highly file system
     * provider specific and therefore not specified.
     * <p>
     * The {@code options} parameter determines how the file is opened. If no options are present
     * then it is equivalent to opening the file with the {@link StandardOpenOption#READ READ}
     * option. In addition to the {@code
     * READ} option, an implementation may also support additional implementation specific options.
     *
     * @param options options specifying how the file is opened
     * @return a new input stream
     * @throws IllegalArgumentException if an invalid combination of options is specified
     * @throws UnsupportedOperationException if an unsupported option is specified
     */
    public InputStream newInputStream(OpenOption... options) {
        if (isAbsent()) {
            return InputStream.nullInputStream();
        }

        try {
            return Files.newInputStream(path, options);
        } catch (IOException e) {
            throw I.quiet(e);
        }
    }

    /**
     * Opens or creates a file, returning an output stream that may be used to write bytes to the
     * file. The resulting stream will not be buffered. The stream will be safe for access by
     * multiple concurrent threads. Whether the returned stream is <i>asynchronously closeable</i>
     * and/or <i>interruptible</i> is highly file system provider specific and therefore not
     * specified.
     * <p>
     * This method opens or creates a file in exactly the manner specified by the
     * {@link Files#newByteChannel(Path,Set,FileAttribute[]) newByteChannel} method with the
     * exception that the {@link StandardOpenOption#READ READ} option may not be present in the
     * array of options. If no options are present then this method works as if the
     * {@link StandardOpenOption#CREATE CREATE}, {@link StandardOpenOption#TRUNCATE_EXISTING
     * TRUNCATE_EXISTING}, and {@link StandardOpenOption#WRITE WRITE} options are present. In other
     * words, it opens the file for writing, creating the file if it doesn't exist, or initially
     * truncating an existing {@link Files#isRegularFile regular-file} to a size of {@code 0} if it
     * exists.
     * <p>
     *
     * @param options options specifying how the file is opened
     * @return a new output stream
     * @throws IllegalArgumentException if {@code options} contains an invalid combination of
     *             options
     * @throws UnsupportedOperationException if an unsupported option is specified
     */
    public OutputStream newOutputStream(OpenOption... options) {
        try {
            if (isAbsent()) {
                parent().create();
            }
            return isAtomicWriting(options) ? new AtomicFileOutputStream(this) : Files.newOutputStream(path, options);
        } catch (IOException e) {
            throw I.quiet(e);
        }
    }

    /**
     * Opens a file for reading, returning a {@code BufferedReader} to read text from the file in an
     * efficient manner. Bytes from the file are decoded into characters using the
     * {@link StandardCharsets#UTF_8 UTF-8} {@link Charset charset}.
     * <p>
     * This method works as if invoking it were equivalent to evaluating the expression: <pre>{@code
     * Files.newBufferedReader(path, StandardCharsets.UTF_8)
     * }</pre>
     *
     * @return a new buffered reader, with default buffer size, to read text from the file
     */
    public BufferedReader newBufferedReader() {
        if (isAbsent()) {
            return new BufferedReader(Reader.nullReader());
        }

        try {
            return Files.newBufferedReader(path);
        } catch (IOException e) {
            throw I.quiet(e);
        }
    }

    /**
     * Opens or creates a file for writing, returning a {@code BufferedWriter} to write text to the
     * file in an efficient manner. The text is encoded into bytes for writing using the
     * {@link StandardCharsets#UTF_8 UTF-8} {@link Charset charset}.
     * <p>
     * This method works as if invoking it were equivalent to evaluating the expression: <pre>{@code
     * Files.newBufferedWriter(path, StandardCharsets.UTF_8, options)
     * }</pre>
     *
     * @param options options specifying how the file is opened
     * @return a new buffered writer, with default buffer size, to write text to the file
     * @throws IllegalArgumentException if {@code options} contains an invalid combination of
     *             options
     * @throws UnsupportedOperationException if an unsupported option is specified
     */
    public BufferedWriter newBufferedWriter(OpenOption... options) {
        return newBufferedWriter(StandardCharsets.UTF_8, options);
    }

    /**
     * Opens or creates a file for writing, returning a {@code BufferedWriter} to write text to the
     * file in an efficient manner. The text is encoded into bytes for writing using the
     * {@link StandardCharsets#UTF_8 UTF-8} {@link Charset charset}.
     * <p>
     * This method works as if invoking it were equivalent to evaluating the expression: <pre>{@code
     * Files.newBufferedWriter(path, StandardCharsets.UTF_8, options)
     * }</pre>
     *
     * @param options options specifying how the file is opened
     * @return a new buffered writer, with default buffer size, to write text to the file
     * @throws IllegalArgumentException if {@code options} contains an invalid combination of
     *             options
     * @throws UnsupportedOperationException if an unsupported option is specified
     */
    public BufferedWriter newBufferedWriter(Charset charset, OpenOption... options) {
        try {
            if (isAbsent()) {
                parent().create();
            }
            return isAtomicWriting(options) ? new BufferedWriter(new OutputStreamWriter(new AtomicFileOutputStream(this), charset))
                    : Files.newBufferedWriter(path, options);
        } catch (IOException e) {
            throw I.quiet(e);
        }
    }

    /**
     * Check the atomic writing option.
     *
     * @param options
     * @return
     */
    private boolean isAtomicWriting(OpenOption[] options) {
        Set<OpenOption> set = Set.of(options);
        return set.contains(Option.ATOMIC_WRITE) && !set.contains(StandardOpenOption.APPEND);
    }

    /**
     * Opens or creates a file, returning a seekable byte channel to access the file.
     * <p>
     * This method opens or creates a file in exactly the manner specified by the
     * {@link FileChannel#open(Path,Set,FileAttribute[])} method.
     *
     * @param options options specifying how the file is opened
     * @return a new seekable byte channel
     * @throws IllegalArgumentException if the set contains an invalid combination of options
     * @throws UnsupportedOperationException if an unsupported open option is specified
     * @see java.nio.channels.FileChannel#open(Path,OpenOption[])
     */
    public FileChannel newFileChannel(OpenOption... options) {
        try {
            if (isAbsent()) {
                parent().create();
            }
            return FileChannel.open(path, options);
        } catch (IOException e) {
            throw I.quiet(e);
        }
    }

    /**
     * Reads all the bytes from a file. The method ensures that the file is closed when all bytes
     * have been read or an I/O error, or other runtime exception, is thrown.
     * <p>
     * Note that this method is intended for simple cases where it is convenient to read all bytes
     * into a byte array. It is not intended for reading in large files.
     *
     * @return a byte array containing the bytes read from the file
     * @throws OutOfMemoryError if an array of the required size cannot be allocated, for example
     *             the file is larger that {@code 2GB}
     */
    public byte[] bytes() {
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            throw new IOError(e);
        }
    }

    /**
     * Reads all content from a file into a string, decoding from bytes to characters using the
     * {@link StandardCharsets#UTF_8 UTF-8} {@link Charset charset}. The method ensures that the
     * file is closed when all content have been read or an I/O error, or other runtime exception,
     * is thrown.
     * <p>
     * This method is equivalent to: {@code readString(path, StandardCharsets.UTF_8) }
     *
     * @return a String containing the content read from the file
     * @throws OutOfMemoryError if the file is extremely large, for example larger than {@code 2GB}
     */
    public String text() {
        return text(StandardCharsets.UTF_8);
    }

    /**
     * Reads all characters from a file into a string, decoding from bytes to characters using the
     * specified {@linkplain Charset charset}. The method ensures that the file is closed when all
     * content have been read or an I/O error, or other runtime exception, is thrown.
     * <p>
     * This method reads all content including the line separators in the middle and/or at the end.
     * The resulting string will contain line separators as they appear in the file.
     *
     * @param charset the charset to use for decoding
     * @return a String containing the content read from the file
     * @throws OutOfMemoryError if the file is extremely large, for example larger than {@code 2GB}
     */
    public String text(Charset charset) {
        try {
            return Files.readString(path, charset);
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * Write lines of text to a file. Each line is a char sequence and is written to the file in
     * sequence with each line terminated by the platform's line separator, as defined by the system
     * property {@code
     * line.separator}. Characters are encoded into bytes using the specified charset.
     * <p>
     * The {@code options} parameter specifies how the file is created or opened. If no options are
     * present then this method works as if the {@link StandardOpenOption#CREATE CREATE},
     * {@link StandardOpenOption#TRUNCATE_EXISTING TRUNCATE_EXISTING}, and
     * {@link StandardOpenOption#WRITE WRITE} options are present. In other words, it opens the file
     * for writing, creating the file if it doesn't exist, or initially truncating an existing
     * {@link Files#isRegularFile regular-file} to a size of {@code 0}. The method ensures that the
     * file is closed when all lines have been written (or an I/O error or other runtime exception
     * is thrown). If an I/O error occurs then it may do so after the file has been created or
     * truncated, or after some bytes have been written to the file.
     *
     * @param lines an object to iterate over the char sequences
     * @return the path
     * @throws IllegalArgumentException if {@code options} contains an invalid combination of
     *             options
     * @throws UnsupportedOperationException if an unsupported option is specified
     */
    public File text(String... lines) {
        return text(StandardCharsets.UTF_8, lines);
    }

    /**
     * Write lines of text to a file. Each line is a char sequence and is written to the file in
     * sequence with each line terminated by the platform's line separator, as defined by the system
     * property {@code
     * line.separator}. Characters are encoded into bytes using the specified charset.
     * <p>
     * The {@code options} parameter specifies how the file is created or opened. If no options are
     * present then this method works as if the {@link StandardOpenOption#CREATE CREATE},
     * {@link StandardOpenOption#TRUNCATE_EXISTING TRUNCATE_EXISTING}, and
     * {@link StandardOpenOption#WRITE WRITE} options are present. In other words, it opens the file
     * for writing, creating the file if it doesn't exist, or initially truncating an existing
     * {@link Files#isRegularFile regular-file} to a size of {@code 0}. The method ensures that the
     * file is closed when all lines have been written (or an I/O error or other runtime exception
     * is thrown). If an I/O error occurs then it may do so after the file has been created or
     * truncated, or after some bytes have been written to the file.
     *
     * @param lines an object to iterate over the char sequences
     * @return the path
     * @throws IllegalArgumentException if {@code options} contains an invalid combination of
     *             options
     * @throws UnsupportedOperationException if an unsupported option is specified
     */
    public File text(Iterable<String> lines, OpenOption... options) {
        return text(StandardCharsets.UTF_8, lines, options);
    }

    /**
     * Write lines of text to a file. Each line is a char sequence and is written to the file in
     * sequence with each line terminated by the platform's line separator, as defined by the system
     * property {@code
     * line.separator}. Characters are encoded into bytes using the specified charset.
     * <p>
     * The {@code options} parameter specifies how the file is created or opened. If no options are
     * present then this method works as if the {@link StandardOpenOption#CREATE CREATE},
     * {@link StandardOpenOption#TRUNCATE_EXISTING TRUNCATE_EXISTING}, and
     * {@link StandardOpenOption#WRITE WRITE} options are present. In other words, it opens the file
     * for writing, creating the file if it doesn't exist, or initially truncating an existing
     * {@link Files#isRegularFile regular-file} to a size of {@code 0}. The method ensures that the
     * file is closed when all lines have been written (or an I/O error or other runtime exception
     * is thrown). If an I/O error occurs then it may do so after the file has been created or
     * truncated, or after some bytes have been written to the file.
     *
     * @param charset the charset to use for encoding
     * @param lines an object to iterate over the char sequences
     * @return the path
     * @throws IllegalArgumentException if {@code options} contains an invalid combination of
     *             options
     * @throws UnsupportedOperationException if an unsupported option is specified
     */
    public File text(Charset charset, String... lines) {
        return text(charset, List.of(lines));
    }

    /**
     * Write lines of text to a file. Each line is a char sequence and is written to the file in
     * sequence with each line terminated by the platform's line separator, as defined by the system
     * property {@code
     * line.separator}. Characters are encoded into bytes using the specified charset.
     * <p>
     * The {@code options} parameter specifies how the file is created or opened. If no options are
     * present then this method works as if the {@link StandardOpenOption#CREATE CREATE},
     * {@link StandardOpenOption#TRUNCATE_EXISTING TRUNCATE_EXISTING}, and
     * {@link StandardOpenOption#WRITE WRITE} options are present. In other words, it opens the file
     * for writing, creating the file if it doesn't exist, or initially truncating an existing
     * {@link Files#isRegularFile regular-file} to a size of {@code 0}. The method ensures that the
     * file is closed when all lines have been written (or an I/O error or other runtime exception
     * is thrown). If an I/O error occurs then it may do so after the file has been created or
     * truncated, or after some bytes have been written to the file.
     *
     * @param charset the charset to use for encoding
     * @param lines an object to iterate over the char sequences
     * @return the path
     * @throws IllegalArgumentException if {@code options} contains an invalid combination of
     *             options
     * @throws UnsupportedOperationException if an unsupported option is specified
     */
    public File text(Charset charset, Iterable<String> lines, OpenOption... options) {
        try {
            try (BufferedWriter writer = newBufferedWriter(charset, options)) {
                Iterator<String> iterator = lines.iterator();
                boolean hasNext = iterator.hasNext();
                while (hasNext) {
                    writer.append(iterator.next());

                    hasNext = iterator.hasNext();
                    if (hasNext) {
                        writer.newLine();
                    }
                }
            }
        } catch (IOException e) {
            throw new IOError(e);
        }
        return this;
    }

    /**
     * Write lines of text to a file. Each line is a char sequence and is written to the file in
     * sequence with each line terminated by the platform's line separator, as defined by the system
     * property {@code
     * line.separator}. Characters are encoded into bytes using the specified charset.
     * <p>
     * The {@code options} parameter specifies how the file is created or opened. If no options are
     * present then this method works as if the {@link StandardOpenOption#CREATE CREATE},
     * {@link StandardOpenOption#TRUNCATE_EXISTING TRUNCATE_EXISTING}, and
     * {@link StandardOpenOption#WRITE WRITE} options are present. In other words, it opens the file
     * for writing, creating the file if it doesn't exist, or initially truncating an existing
     * {@link Files#isRegularFile regular-file} to a size of {@code 0}. The method ensures that the
     * file is closed when all lines have been written (or an I/O error or other runtime exception
     * is thrown). If an I/O error occurs then it may do so after the file has been created or
     * truncated, or after some bytes have been written to the file.
     *
     * @param lines an object to iterate over the char sequences
     * @return the path
     * @throws IllegalArgumentException if {@code options} contains an invalid combination of
     *             options
     * @throws UnsupportedOperationException if an unsupported option is specified
     */
    public File textAtTail(String... lines) {
        return textAtTail(StandardCharsets.UTF_8, lines);
    }

    /**
     * Write lines of text to a file. Each line is a char sequence and is written to the file in
     * sequence with each line terminated by the platform's line separator, as defined by the system
     * property {@code
     * line.separator}. Characters are encoded into bytes using the specified charset.
     * <p>
     * The {@code options} parameter specifies how the file is created or opened. If no options are
     * present then this method works as if the {@link StandardOpenOption#CREATE CREATE},
     * {@link StandardOpenOption#TRUNCATE_EXISTING TRUNCATE_EXISTING}, and
     * {@link StandardOpenOption#WRITE WRITE} options are present. In other words, it opens the file
     * for writing, creating the file if it doesn't exist, or initially truncating an existing
     * {@link Files#isRegularFile regular-file} to a size of {@code 0}. The method ensures that the
     * file is closed when all lines have been written (or an I/O error or other runtime exception
     * is thrown). If an I/O error occurs then it may do so after the file has been created or
     * truncated, or after some bytes have been written to the file.
     *
     * @param lines an object to iterate over the char sequences
     * @return the path
     * @throws IllegalArgumentException if {@code options} contains an invalid combination of
     *             options
     * @throws UnsupportedOperationException if an unsupported option is specified
     */
    public File textAtTail(Iterable<String> lines) {
        return textAtTail(StandardCharsets.UTF_8, lines);
    }

    /**
     * Write lines of text to a file. Each line is a char sequence and is written to the file in
     * sequence with each line terminated by the platform's line separator, as defined by the system
     * property {@code
     * line.separator}. Characters are encoded into bytes using the specified charset.
     * <p>
     * The {@code options} parameter specifies how the file is created or opened. If no options are
     * present then this method works as if the {@link StandardOpenOption#CREATE CREATE},
     * {@link StandardOpenOption#TRUNCATE_EXISTING TRUNCATE_EXISTING}, and
     * {@link StandardOpenOption#WRITE WRITE} options are present. In other words, it opens the file
     * for writing, creating the file if it doesn't exist, or initially truncating an existing
     * {@link Files#isRegularFile regular-file} to a size of {@code 0}. The method ensures that the
     * file is closed when all lines have been written (or an I/O error or other runtime exception
     * is thrown). If an I/O error occurs then it may do so after the file has been created or
     * truncated, or after some bytes have been written to the file.
     *
     * @param charset the charset to use for encoding
     * @param lines an object to iterate over the char sequences
     * @return the path
     * @throws IllegalArgumentException if {@code options} contains an invalid combination of
     *             options
     * @throws UnsupportedOperationException if an unsupported option is specified
     */
    public File textAtTail(Charset charset, String... lines) {
        return textAtTail(charset, List.of(lines));
    }

    /**
     * Write lines of text to a file. Each line is a char sequence and is written to the file in
     * sequence with each line terminated by the platform's line separator, as defined by the system
     * property {@code
     * line.separator}. Characters are encoded into bytes using the specified charset.
     * <p>
     * The {@code options} parameter specifies how the file is created or opened. If no options are
     * present then this method works as if the {@link StandardOpenOption#CREATE CREATE},
     * {@link StandardOpenOption#TRUNCATE_EXISTING TRUNCATE_EXISTING}, and
     * {@link StandardOpenOption#WRITE WRITE} options are present. In other words, it opens the file
     * for writing, creating the file if it doesn't exist, or initially truncating an existing
     * {@link Files#isRegularFile regular-file} to a size of {@code 0}. The method ensures that the
     * file is closed when all lines have been written (or an I/O error or other runtime exception
     * is thrown). If an I/O error occurs then it may do so after the file has been created or
     * truncated, or after some bytes have been written to the file.
     *
     * @param charset the charset to use for encoding
     * @param lines an object to iterate over the char sequences
     * @return the path
     * @throws IllegalArgumentException if {@code options} contains an invalid combination of
     *             options
     * @throws UnsupportedOperationException if an unsupported option is specified
     */
    public File textAtTail(Charset charset, Iterable<String> lines) {
        return text(charset, lines, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /**
     * Replace text contents.
     *
     * @param replacer
     * @return
     */
    public File text(Function<String, String> replacer) {
        if (replacer != null && isPresent()) {
            try {
                Files.writeString(path, replacer.apply(text()));
            } catch (IOException e) {
                throw I.quiet(e);
            }
        }
        return this;
    }

    /**
     * Read all lines from a file as a {@code Stream}. Unlike
     * {@link Files#readAllLines(Path, Charset) readAllLines}, this method does not read all lines
     * into a {@code List}, but instead populates lazily as the stream is consumed.
     * <p>
     * Bytes from the file are decoded into characters using the specified charset and the same line
     * terminators as specified by {@code
     * readAllLines} are supported.
     * <p>
     * The returned stream contains a reference to an open file. The file is closed by closing the
     * stream.
     * <p>
     * The file contents should not be modified during the execution of the terminal stream
     * operation. Otherwise, the result of the terminal stream operation is undefined.
     * <p>
     * After this method returns, then any subsequent I/O exception that occurs while reading from
     * the file or when a malformed or unmappable byte sequence is read, is wrapped in an
     * {@link UncheckedIOException} that will be thrown from the {@link java.util.stream.Stream}
     * method that caused the read to take place. In case an {@code IOException} is thrown when
     * closing the file, it is also wrapped as an {@code UncheckedIOException}.
     *
     * @return the lines from the file as a {@code Stream}
     */
    public Signal<String> lines() {
        return lines(StandardCharsets.UTF_8);
    }

    /**
     * Read all lines from a file as a {@code Stream}. Unlike
     * {@link Files#readAllLines(Path, Charset) readAllLines}, this method does not read all lines
     * into a {@code List}, but instead populates lazily as the stream is consumed.
     * <p>
     * Bytes from the file are decoded into characters using the specified charset and the same line
     * terminators as specified by {@code
     * readAllLines} are supported.
     * <p>
     * The returned stream contains a reference to an open file. The file is closed by closing the
     * stream.
     * <p>
     * The file contents should not be modified during the execution of the terminal stream
     * operation. Otherwise, the result of the terminal stream operation is undefined.
     * <p>
     * After this method returns, then any subsequent I/O exception that occurs while reading from
     * the file or when a malformed or unmappable byte sequence is read, is wrapped in an
     * {@link UncheckedIOException} that will be thrown from the {@link java.util.stream.Stream}
     * method that caused the read to take place. In case an {@code IOException} is thrown when
     * closing the file, it is also wrapped as an {@code UncheckedIOException}.
     *
     * @param charset the charset to use for decoding
     * @return the lines from the file as a {@code Stream}
     */
    public Signal<String> lines(Charset charset) {
        return new Signal<>((observer, disposer) -> {
            if (isAbsent()) {
                observer.complete();
                return disposer;
            }

            try (BufferedReader reader = Files.newBufferedReader(path, charset)) {
                String line = null;
                while (!disposer.isDisposed() && (line = reader.readLine()) != null) {
                    observer.accept(line);
                }
            } catch (IOException e) {
                throw I.quiet(e);
            }
            return disposer;
        });
    }

    /**
     * Write your data to the passing buffered writer.
     *
     * @param writer
     * @return
     */
    public File write(WiseConsumer<Writer> writer, OpenOption... options) {
        if (writer != null) {
            try (BufferedWriter out = newBufferedWriter(options)) {
                writer.accept(out);
            } catch (IOException e) {
                throw I.quiet(e);
            }
        }
        return this;
    }

    /**
     * Write the specified data to this {@link File}.
     *
     * @param data
     * @return
     */
    public File writeFrom(InputStream data, OpenOption... options) {
        if (data != null) {
            try (InputStream in = data; OutputStream out = newOutputStream(options)) {
                in.transferTo(out);
            } catch (IOException e) {
                throw I.quiet(e);
            }
        }
        return this;
    }

    /**
     * Write the specified data to this {@link File}.
     *
     * @param data
     * @return
     */
    public File writeFrom(Reader data, OpenOption... options) {
        if (data != null) {
            try (Reader in = data; Writer out = newBufferedWriter(options)) {
                in.transferTo(out);
            } catch (IOException e) {
                throw I.quiet(e);
            }
        }
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected File convert(Path path) {
        return Locator.file(path);
    }

    /**
     * Detect archive file system.
     *
     * @param file A target archive file.
     * @return An archive.
     */
    private static Path detectFileSystetm(File file) {
        if (Archiver7.supports(file)) {
            return Archiver7.open(file).getPath("/");
        }

        for (FileSystemProvider provider : FileSystemProvider.installedProviders()) {
            try {
                Path root = provider.newFileSystem(file.path, Map.of()).getPath("/");

                // check file names
                Files.walk(root).forEach(Path::toString);

                return root;
            } catch (UnsupportedOperationException e) {
                // skip
            } catch (Throwable e) {
                try {
                    return provider.newFileSystem(file.path, Map.of("encoding", "ISO_8859_1")).getPath("/");
                } catch (IOException io) {
                    throw I.quiet(io);
                }
            }
        }
        throw new FileSystemNotFoundException(file.path());
    }
}
