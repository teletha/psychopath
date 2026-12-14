/*
 * Copyright (C) 2026 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 *
 *          https://opensource.org/licenses/MIT
 */
package psychopath;

import static java.lang.foreign.MemoryLayout.PathElement.groupElement;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/** Unbuffered Win32 copying for large files on a local volume. */
final class WindowsFileCopy {

    private static final long LARGE_FILE = 64L * 1024 * 1024;

    private static final int NO_BUFFERING = 0x1000;

    private WindowsFileCopy() {
    }

    /** Cheap test for selecting a worker count and volume throttle before checking individual files. */
    static boolean candidate(Path from, Path to, long size) {
        if (size < LARGE_FILE || !Volumes.onDisk(from) || !Volumes.onDisk(to) || !Volumes.windows()) {
            return false;
        }
        Path root = from.toAbsolutePath().getRoot();
        return root.equals(to.toAbsolutePath().getRoot()) && !Volumes.remote(root) && Native.COPY != null;
    }

    /** Returns -1 when the ordinary stream should handle the file instead. */
    static long copy(Path from, Path to, long size, boolean replace, BooleanSupplier stopped, LongConsumer progress)
            throws IOException {
        if (!candidate(from, to, size) || !Files.isRegularFile(from, NOFOLLOW_LINKS) || Files.isSymbolicLink(to)
                || !Volumes.renameable(from, to)) {
            return -1;
        }
        if (Files.exists(to) && Files.isSameFile(from, to)) {
            throw new FileAlreadyExistsException(to.toString(), from.toString(), "Source and destination are the same file");
        }
        // Publish the new file under its real name only after the whole copy succeeds.
        try (Staged staging = new Staged(Files.createTempFile(to.toAbsolutePath().getParent(), ".psychopath-copy-", ".tmp"))) {
            Callback callback = new Callback(size, stopped, progress);
            int error = Native.copy(from, staging.path(), callback);
            if (callback.failure != null) {
                throw new IOException("The copy progress callback failed", callback.failure);
            }
            if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("The copy was cancelled");
            }
            if (error != 0) {
                // A filesystem filter may refuse unbuffered I/O. Falling back is safe before any
                // bytes have been reported to the transfer.
                if (callback.reported == 0 && (error == 1 || error == 50 || error == 87)) {
                    return -1;
                }
                throw new FileSystemException(from.toString(), to.toString(), "Windows copy error " + error);
            }
            long written = Files.size(staging.path());
            if (replace) {
                Files.move(staging.path(), to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(staging.path(), to);
            }
            callback.advance(written);
            return written;
        }
    }

    private record Staged(Path path) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            try {
                Files.deleteIfExists(path);
            } catch (AccessDeniedException e) {
                // CopyFileEx can preserve the source's read-only bit on the staging file.
                Files.setAttribute(path, "dos:readonly", false, NOFOLLOW_LINKS);
                Files.deleteIfExists(path);
            }
        }
    }

    private static final class Callback {
        private final long size;
        private final BooleanSupplier stopped;
        private final LongConsumer progress;
        private long reported;
        private Throwable failure;

        private Callback(long size, BooleanSupplier stopped, LongConsumer progress) {
            this.size = size;
            this.stopped = stopped;
            this.progress = progress;
        }

        private void advance(long transferred) {
            if (transferred > reported) {
                progress.accept(transferred - reported);
                reported = transferred;
            }
        }

        private int chunk(long total, long transferred, long streamSize, long streamTransferred, int stream,
                int reason, MemorySegment source, MemorySegment target, MemorySegment context) {
            try {
                if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    return 1; // PROGRESS_CANCEL
                }
                advance(Math.min(size, transferred));
                return 0; // PROGRESS_CONTINUE
            } catch (Throwable e) {
                failure = e;
                return 1;
            }
        }
    }

    private static final class Native {
        private static final Linker LINKER = Linker.nativeLinker();
        private static final Linker.Option CAPTURE = Linker.Option.captureCallState("GetLastError");
        private static final MemoryLayout STATE = Linker.Option.captureStateLayout();
        private static final long LAST_ERROR = STATE.byteOffset(groupElement("GetLastError"));
        private static final FunctionDescriptor CHUNK = FunctionDescriptor.of(JAVA_INT,
                JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS);
        private static final MethodHandle CALLBACK = callback();
        private static final MethodHandle COPY = bind();

        private static MethodHandle callback() {
            try {
                return MethodHandles.lookup().findVirtual(Callback.class, "chunk", CHUNK.toMethodType());
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private static MethodHandle bind() {
            try {
                SymbolLookup kernel = SymbolLookup.libraryLookup("kernel32.dll", Arena.global());
                return LINKER.downcallHandle(kernel.findOrThrow("CopyFileExW"),
                        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT), CAPTURE);
            } catch (RuntimeException | LinkageError unavailable) {
                return null;
            }
        }

        private static int copy(Path source, Path staging, Callback callback) throws IOException {
            try (Arena arena = Arena.ofShared()) {
                MemorySegment from = Volumes.wide(arena, extended(source));
                MemorySegment to = Volumes.wide(arena, extended(staging));
                MemorySegment stub = LINKER.upcallStub(CALLBACK.bindTo(callback), CHUNK, arena);
                MemorySegment state = arena.allocate(STATE);
                int copied = (int) COPY.invokeExact(state, from, to, stub, MemorySegment.NULL, MemorySegment.NULL, NO_BUFFERING);
                return copied != 0 ? 0 : state.get(JAVA_INT, LAST_ERROR);
            } catch (Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IOException("Could not call CopyFileExW", e);
            }
        }

        private static String extended(Path path) {
            // Extended Win32 paths do not resolve "." and ".." components.
            String text = path.toAbsolutePath().normalize().toString();
            return text.startsWith("\\\\?\\") ? text : "\\\\?\\" + text;
        }
    }
}
