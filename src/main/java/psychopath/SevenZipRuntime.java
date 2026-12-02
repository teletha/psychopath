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
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.jar.JarFile;
import java.util.jar.JarEntry;
import java.util.Properties;

import net.sf.sevenzipjbinding.SevenZip;

/**
 * Initializes the API-only SevenZipJBinding dependency with a pinned native JAR.
 * HTTPS downloads are SHA-256 verified and cached under user.home; process locks
 * serialize installation and loading plus initialization is synchronized on SevenZip.
 * Linux libc detection fails closed when it cannot safely classify the runtime.
 */
final class SevenZipRuntime {

    static final String VERSION = "26.06-2.3";
    private static final String NATIVE_ARTIFACT = "sevenzipjbinding";
    private static final String BASE = "https://repo.maven.apache.org/maven2/net/sf/sevenzipjbinding/";
    private static final java.util.Map<String, String> HASHES = java.util.Map.of(
            "Windows-amd64", "ee25471f950bc6b67adc8cde7d83875775c515895fa21c53ec9fa7bc544f6097",
            "Windows-arm64", "e8152fd3cbeb5a55b1235b9a039e95a800e9d70da5be6b40fb4168211d6da722",
            "Windows-x86", "4f2314b5935595511b321008a41aa3b889e1be23b7a0115b5e97923db4a2cf84",
            "Linux-amd64-glibc", "87eaf67c89ed51247d5b42f66975f53ee6fb7b1ea0d014d1f66184f60d48cf60",
            "Linux-arm64-glibc", "46730d0bf1720402d757bf595fe4c64268bef7ea8cfa4c1e58dca8da406164f8",
            "Linux-amd64-musl", "b96f7df1d250f2779eab9a46be5f855cf207df14a396ba03fe2b0c3877c8bcc9",
            "Linux-arm64-musl", "553d719f50926a875ff73b4b367d80e2dc9085da84556c1ea6cab8f79285976b",
            "Mac-amd64", "6cc8d58b55838ee23da81c5c0e8c050d29e507dcbed46a42fe789890e8e520e9",
            "Mac-arm64", "15bf79f8c5266e5508e6639f896b14084485b5fe8e6b2a492afdee7b1888ac7c");
    private static boolean initialized;

    private SevenZipRuntime() {
    }

    /** Downloads/verifies and loads the native library once for this process. */
    static synchronized void initialize() {
        if (initialized) return;
        Platform platform = null;
        try {
            String apiVersion = SevenZip.getSevenZipJBindingVersion();
            if (!VERSION.equals(apiVersion))
                throw new IllegalStateException("SevenZip API version " + apiVersion + " does not match native version " + VERSION);
            if (SevenZip.isInitializedSuccessfully()) {
                throw new IllegalStateException("SevenZipJBinding was initialized externally; refusing unpinned native configuration");
            }
            platform = platform(System.getProperty("os.name"), System.getProperty("os.arch"));
            Path root = Path.of(System.getProperty("user.home"), "psychopath-archiver", VERSION, platform.id);
            Files.createDirectories(root);
            Path jar = root.resolve(NATIVE_ARTIFACT + "-" + VERSION + ".jar");
            Path lockPath = root.resolve("download.lock");
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = channel.lock()) {
                if (!Files.exists(jar)) download(jar, platform);
                verify(jar, HASHES.get(platform.id));
                Path nativeFile = extract(jar, root, platform);
                synchronized (SevenZip.class) {
                    if (SevenZip.isInitializedSuccessfully())
                        throw new IllegalStateException("SevenZipJBinding was initialized externally during runtime setup");
                    System.load(nativeFile.toAbsolutePath().toString());
                    SevenZip.initLoadedLibraries();
                    if (!SevenZip.isInitializedSuccessfully())
                        throw new IllegalStateException("SevenZipJBinding native initialization did not succeed");
                    initialized = true;
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Unable to initialize SevenZipJBinding " + VERSION + " on " + System.getProperty("os.name")
                    + "/" + System.getProperty("os.arch") + (platform == null ? "" : " (" + platform.id + ")"), e);
        } catch (LinkageError e) {
            throw new IllegalStateException("Unable to link SevenZipJBinding " + VERSION + " on " + System.getProperty("os.name")
                    + "/" + System.getProperty("os.arch") + (platform == null ? "" : " (" + platform.id + ")"), e);
        }
    }

    /** Maps operating system and architecture names to a supported native artifact. */
    static Platform platform(String os, String architecture) {
        String name = os.toLowerCase(Locale.ROOT), arch = architecture.toLowerCase(Locale.ROOT);
        String cpu = switch (arch) {
            case "amd64", "x86_64", "x64" -> "amd64";
            case "aarch64", "arm64" -> "arm64";
            case "x86", "i386", "i486", "i586", "i686" -> "x86";
            default -> throw new IllegalArgumentException("Unsupported native architecture: " + architecture);
        };
        if (name.startsWith("windows")) {
            if (cpu.equals("arm64")) return new Platform("Windows-arm64", "Windows-arm64/lib7-Zip-JBinding.dll");
            if (cpu.equals("amd64")) return new Platform("Windows-amd64", "Windows-amd64/lib7-Zip-JBinding.dll");
            if (cpu.equals("x86")) return new Platform("Windows-x86", "Windows-x86/lib7-Zip-JBinding.dll");
        }
        if (name.startsWith("mac") || name.startsWith("darwin")) {
            if (cpu.equals("amd64")) return new Platform("Mac-amd64", "Mac-x86_64/lib7-Zip-JBinding.dylib");
            if (cpu.equals("arm64")) return new Platform("Mac-arm64", "Mac-arm64/lib7-Zip-JBinding.dylib");
        }
        if (name.startsWith("linux")) {
            if (!cpu.equals("amd64") && !cpu.equals("arm64"))
                throw new IllegalArgumentException("Unsupported Linux native architecture: " + architecture);
            String libc;
            try {
                libc = linuxLibc();
            } catch (IOException e) {
                throw new IllegalArgumentException("Cannot safely determine Linux libc", e);
            }
            String id = "Linux-" + cpu + "-" + libc;
            return new Platform(id, "Linux-" + cpu + (libc.equals("musl") ? "-musl" : "") + "/lib7-Zip-JBinding.so");
        }
        throw new IllegalArgumentException("Unsupported native platform: " + os + " " + architecture);
    }

    private static String linuxLibc() throws IOException {
        Path maps = Path.of("/proc/self/maps");
        String content = Files.isReadable(maps) ? Files.readString(maps) : "";
        return classifyLibc(content,
                Files.exists(Path.of("/etc/alpine-release")) || Files.exists(Path.of("/lib/ld-musl-x86_64.so.1"))
                        || Files.exists(Path.of("/lib/ld-musl-aarch64.so.1")),
                Files.exists(Path.of("/lib/ld-linux-x86-64.so.2")) || Files.exists(Path.of("/lib64/ld-linux-x86-64.so.2"))
                        || Files.exists(Path.of("/lib/ld-linux-aarch64.so.1")) || Files.exists(Path.of("/lib64/ld-linux-aarch64.so.1")));
    }

    /** Classifies Linux libc from mappings and exclusive filesystem hints. */
    static String classifyLibc(String mappings, boolean muslHint, boolean glibcHint) throws IOException {
        boolean musl = mappings.contains("ld-musl-");
        boolean glibc = mappings.contains("ld-linux-") || mappings.contains("libc.so.6");
        if (musl && glibc) throw new IOException("Conflicting libc mappings");
        if (musl) return "musl";
        if (glibc) return "glibc";
        if (muslHint != glibcHint) return muslHint ? "musl" : "glibc";
        throw new IOException("Cannot determine Linux libc (glibc or musl); refusing native fallback");
    }

    private static void download(Path destination, Platform platform) throws IOException {
        download(destination, platform, () -> {
            URL url = new URL(BASE + artifactName(platform) + "/" + VERSION + "/" + artifactName(platform) + "-" + VERSION + ".jar");
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(30000);
            connection.setInstanceFollowRedirects(false);
            if (!"https".equalsIgnoreCase(url.getProtocol())) throw new IOException("HTTPS required");
            return new java.io.FilterInputStream(connection.getInputStream()) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        connection.disconnect();
                    }
                }
            };
        });
    }

    private static String artifactName(Platform platform) {
        String artifact = NATIVE_ARTIFACT + "-" + platform.id.toLowerCase(Locale.ROOT)
                .replace("mac-amd64", "mac-x86_64")
                .replace("linux-amd64-glibc", "linux-amd64")
                .replace("linux-arm64-glibc", "linux-arm64");
        return artifact;
    }

    /** Downloads to staging, verifies the pinned digest, then atomically publishes. */
    static void download(Path destination, Platform platform, InputStreamSource source) throws IOException {
        if (Files.exists(destination)) {
            verify(destination, HASHES.get(platform.id));
            return;
        }
        Path staging = Files.createTempFile(destination.getParent(), "sevenzip-", ".part");
        try {
            try (InputStream in = source.open()) {
                Files.copy(in, staging, StandardCopyOption.REPLACE_EXISTING);
            }
            verify(staging, HASHES.get(platform.id));
            try {
                Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.FileAlreadyExistsException raced) {
                verify(destination, HASHES.get(platform.id));
            }
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    @FunctionalInterface
    /** Supplies the artifact stream, allowing download transport to be isolated. */
    interface InputStreamSource {
        /** Opens the source stream. */
        InputStream open() throws IOException;
    }

    private static void verify(Path file, String expected) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] bytes = new byte[8192];
            for (int n; (n = in.read(bytes)) >= 0;) digest.update(bytes, 0, n);
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(expected))
            throw new IOException("SevenZip native JAR SHA-256 mismatch: " + file);
    }

    static boolean hasExpectedDigest(Path file, String platformId) {
        String expected = HASHES.get(platformId);
        if (expected == null) return false;
        try {
            verify(file, expected);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static Path extract(Path jar, Path root, Platform platform) throws IOException {
        Path output = root.resolve(platform.entry.substring(platform.entry.lastIndexOf('/') + 1));
        try (JarFile archive = new JarFile(jar.toFile())) {
            String propertiesPath = platform.entry.substring(0, platform.entry.lastIndexOf('/') + 1) + "sevenzipjbinding-lib.properties";
            JarEntry metadata = archive.getJarEntry(propertiesPath);
            if (metadata == null) throw new IOException("Native metadata missing: " + propertiesPath);
            Properties properties = new Properties();
            try (InputStream in = archive.getInputStream(metadata)) {
                properties.load(in);
            }
            JarEntry entry = archive.getJarEntry(platform.entry);
            if (entry == null) throw new IOException("Native entry missing: " + platform.entry);
            boolean declared = properties.stringPropertyNames().stream()
                    .filter(key -> key.matches("lib\\.\\d+\\.name"))
                    .map(properties::getProperty)
                    .anyMatch(platform.entry.substring(platform.entry.lastIndexOf('/') + 1)::equals);
            if (!declared) throw new IOException("Native metadata does not declare entry: " + platform.entry);
            Path normalized = output.toAbsolutePath().normalize();
            if (!normalized.startsWith(root.toAbsolutePath().normalize())) throw new IOException("Unsafe native entry path");
            if (Files.exists(output)) {
                Path existing = Files.createTempFile(root, "native-check-", ".part");
                try {
                    try (InputStream in = archive.getInputStream(entry)) {
                        Files.copy(in, existing, StandardCopyOption.REPLACE_EXISTING);
                    }
                    if (java.util.Arrays.equals(Files.readAllBytes(output), Files.readAllBytes(existing))) return output;
                } finally {
                    Files.deleteIfExists(existing);
                }
            }
            Path temp = Files.createTempFile(root, "native-", ".part");
            try {
                try (InputStream in = archive.getInputStream(entry)) {
                    Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
                }
                Files.move(temp, output, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        return output;
    }

    /** Native artifact identity and the library entry within its JAR. */
    static record Platform(String id, String entry) {
    }
}
