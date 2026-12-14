/*
 * Copyright (C) 2026 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *          https://opensource.org/licenses/MIT
 */
package psychopath;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_CHAR;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * <p>
 * What a {@link Path} really sits on. A rename is instant only on the same volume, and a transfer
 * gains from concurrency only when the storage answers slowly, so the engine asks these questions
 * before it moves a byte.
 * </p>
 * <p>
 * Everything here is a hint: a provider which refuses to answer is treated as a local, ordinary
 * file system, which is the safest assumption to make.
 * </p>
 */
final class Volumes {

    /** {@code DRIVE_REMOTE} from {@code GetDriveTypeW}, i.e. a mapped drive or an UNC path. */
    private static final int DRIVE_REMOTE = 4;

    /** The binding of {@code GetDriveTypeW}, or {@code null} where it is unavailable. */
    private static final MethodHandle DRIVE_TYPE = bindDriveType();

    private Volumes() {
    }

    /**
     * Whether a path is served by the platform file system, rather than by an archive or any other
     * provider which would pay a seek for every chunk.
     *
     * @param path A path to test.
     * @return
     */
    static boolean onDisk(Path path) {
        return path.getFileSystem() == FileSystems.getDefault();
    }

    /**
     * <p>
     * Whether the two paths can be swapped by a rename, which is the difference between an instant
     * move and a full copy.
     * </p>
     * <p>
     * The destination usually does not exist yet, so the comparison walks up to the closest existing
     * ancestor and asks the file stores there.
     * </p>
     *
     * @param source A path to read from.
     * @param target A path to write to.
     * @return
     */
    static boolean renameable(Path source, Path target) {
        if (!onDisk(source) || !onDisk(target)) {
            return false;
        }
        try {
            var store = Files.getFileStore(root(source));
            return store.equals(Files.getFileStore(root(target)));
        } catch (Throwable e) {
            // Providers without file stores (or a race on the ancestors) get the conservative answer.
            return false;
        }
    }

    /**
     * The file store a path sits on, resolved like {@link #renameable} through its closest existing
     * ancestor, or {@code null} where the provider cannot name one.
     *
     * @param path A path to test.
     * @return
     */
    static FileStore fileStore(Path path) {
        try {
            return Files.getFileStore(root(path));
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * Whether the path sits on a network location, where latency and not bandwidth is the limit.
     *
     * @param path A path to test.
     * @return
     */
    static boolean remote(Path path) {
        if (!onDisk(path)) {
            return false;
        }
        String text = path.toAbsolutePath().toString();
        if (text.startsWith("\\\\")) {
            return true;
        }
        if (DRIVE_TYPE == null || text.length() < 2 || text.charAt(1) != ':') {
            return false;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment root = wide(arena, text.substring(0, 2) + "\\");
            return (int) DRIVE_TYPE.invokeExact(root) == DRIVE_REMOTE;
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * The closest existing ancestor, which is what a not-yet-created destination can be compared by.
     */
    private static Path root(Path path) {
        for (Path current = path; current != null; current = current.getParent()) {
            if (Files.exists(current)) {
                return current;
            }
        }
        Path root = path.getRoot();

        return root == null ? path : root;
    }

    /**
     * Binds {@code GetDriveTypeW} once, off Windows or without the native-access option the binding
     * simply stays absent and {@link #remote(Path)} falls back to the literal UNC test.
     */
    private static MethodHandle bindDriveType() {
        if (!windows()) {
            return null;
        }
        try {
            SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
            return Linker.nativeLinker().downcallHandle(kernel32.find("GetDriveTypeW").orElseThrow(),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS));
        } catch (Throwable e) {
            return null;
        }
    }

    static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    /** Allocates a NUL-terminated UTF-16 string, the {@code LPCWSTR} Win32 expects. */
    static MemorySegment wide(Arena arena, String text) {
        MemorySegment string = arena.allocate((long) (text.length() + 1) * Character.BYTES, 2);
        for (int index = 0; index < text.length(); index++) {
            string.set(JAVA_CHAR, (long) index * Character.BYTES, text.charAt(index));
        }
        string.set(JAVA_CHAR, (long) text.length() * Character.BYTES, (char) 0);

        return string;
    }
}
