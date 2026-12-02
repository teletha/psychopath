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

import java.nio.file.FileSystem;
import java.nio.file.Path;
import java.util.Map;
import java.util.WeakHashMap;

/** Tracks the source path for archive filesystem roots without retaining closed filesystems. */
final class ArchiveOrigins {
    private static final Map<FileSystem, Path> sources = new WeakHashMap<>();

    private ArchiveOrigins() {
    }

    /** Associates a virtual root with its original source path when filesystems differ. */
    static synchronized void register(Path root, Path source) {
        if (root != null && source != null && root.getFileSystem() != source.getFileSystem()) {
            sources.put(root.getFileSystem(), source);
        }
    }

    /** Returns the associated source path, or {@code null} when none was recorded. */
    static synchronized Path source(FileSystem fileSystem) {
        return sources.get(fileSystem);
    }
}
