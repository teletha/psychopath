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

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.io.ByteArrayInputStream;
import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SevenZipRuntimeTest {

    @Test
    void normalizeAliases() {
        assertEquals("Windows-amd64", SevenZipRuntime.platform("Windows 11", "x86_64").id());
        assertEquals("Windows-arm64", SevenZipRuntime.platform("Windows 11", "aarch64").id());
        assertEquals("Windows-x86", SevenZipRuntime.platform("Windows 10", "i686").id());
        assertEquals("Mac-arm64", SevenZipRuntime.platform("Darwin", "arm64").id());
        assertEquals("Mac-amd64", SevenZipRuntime.platform("Mac OS X", "x64").id());
    }

    @Test
    void rejectsUnsupported() {
        assertThrows(IllegalArgumentException.class, () -> SevenZipRuntime.platform("FreeBSD", "amd64"));
        assertThrows(IllegalArgumentException.class, () -> SevenZipRuntime.platform("Linux", "riscv64"));
    }

    @Test
    void classifiesLibcFromRunningProcessBeforeFilesystemHints() throws Exception {
        assertEquals("glibc", SevenZipRuntime.classifyLibc("/lib/ld-linux-x86-64.so.2", true, true));
        assertEquals("musl", SevenZipRuntime.classifyLibc("/lib/ld-musl-x86_64.so.1", false, true));
        assertThrows(IOException.class, () -> SevenZipRuntime.classifyLibc("", false, false));
        assertThrows(IOException.class, () -> SevenZipRuntime.classifyLibc("ld-musl-x ld-linux-y", false, false));
    }

    @Test
    void rejectsUntrustedOrPartialNativeJars() throws Exception {
        Path partial = Files.createTempFile("sevenzip-partial", ".jar");
        try {
            Files.writeString(partial, "incomplete");
            assertFalse(SevenZipRuntime.hasExpectedDigest(partial, "Windows-amd64"));
            assertFalse(SevenZipRuntime.hasExpectedDigest(partial, "not-a-platform"));
        } finally {
            Files.deleteIfExists(partial);
        }
    }

    @Test
    void downloadRejectsMismatchWithoutPublishingPartialCache() throws Exception {
        Path root = Files.createTempDirectory("sevenzip-download");
        Path cached = root.resolve("native.jar");
        try {
            assertThrows(IOException.class, () -> SevenZipRuntime.download(cached,
                    SevenZipRuntime.platform("Windows 11", "amd64"),
                    () -> new ByteArrayInputStream("partial".getBytes())));
            assertFalse(Files.exists(cached));
            try (var entries = Files.list(root)) {
                assertEquals(0, entries.count(), "staging file should be cleaned");
            }
        } finally {
            try (var entries = Files.list(root)) {
                for (Path entry : entries.toList()) Files.deleteIfExists(entry);
            }
            Files.deleteIfExists(root);
        }
    }

    @Test
    void downloadDoesNotReplaceExistingCacheOnFailure() throws Exception {
        Path root = Files.createTempDirectory("sevenzip-download");
        Path cached = root.resolve("native.jar");
        byte[] knownBad = "partial".getBytes();
        try {
            Files.write(cached, knownBad);
            assertThrows(IOException.class, () -> SevenZipRuntime.download(cached,
                    SevenZipRuntime.platform("Windows 11", "amd64"),
                    () -> new ByteArrayInputStream(new byte[0])));
            assertArrayEquals(knownBad, Files.readAllBytes(cached));
        } finally {
            Files.deleteIfExists(cached);
            Files.deleteIfExists(root);
        }
    }

    @Test
    void downloadReusesVerifiedCachedJarWithoutOpeningSource(@TempDir Path root) throws Exception {
        SevenZipRuntime.initialize();
        SevenZipRuntime.Platform platform = SevenZipRuntime.platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        Path official = Path.of(System.getProperty("user.home"), "psychopath-archiver", SevenZipRuntime.VERSION, platform.id(),
                "sevenzipjbinding-" + SevenZipRuntime.VERSION + ".jar");
        Path cached = root.resolve("native.jar");
        Files.copy(official, cached);
        byte[] original = Files.readAllBytes(cached);

        SevenZipRuntime.download(cached, platform, () -> {
            throw new AssertionError("cache should be reused");
        });
        assertArrayEquals(original, Files.readAllBytes(cached));
    }
}
