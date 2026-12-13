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

import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;

/**
 * <p>
 * A measurement, not a correctness test: it stays out of a normal run unless
 * {@code -Dpsychopath.bench=true} is given. The corpus is built on the local disk and aimed at
 * {@code -Dpsychopath.bench.target=<directory>}, a network share being the case worth measuring.
 * </p>
 * <p>
 * Each variant runs against its own destination folder, so the numbers describe the same bytes
 * rather than whatever a previous round left cached.
 * </p>
 *
 * <pre>
 * {@code mvn -Dtest=TransferBenchmarkTest -Dpsychopath.bench=true -Dpsychopath.bench.target=N:/.psychopath-bench test}
 * </pre>
 */
class TransferBenchmarkTest {

    /** Small files, which is where a share spends most of its time on round trips. */
    private static final int SMALL_FILES = 200;

    private static final int SMALL_SIZE = 64 * 1024;

    /** One large file, which is where reading and writing can overlap. */
    private static final int LARGE_SIZE = 64 * 1024 * 1024;

    private static final Path scratch = Path.of("target/bench-corpus");

    private static Path target;

    private static final List<String> lines = new ArrayList();

    private static long smallBytes;

    private static long corpus;

    @BeforeAll
    static void buildCorpus() throws IOException {
        Assumptions.assumeTrue(Boolean.getBoolean("psychopath.bench"), "enable with -Dpsychopath.bench=true");

        delete(scratch);
        Path small = Files.createDirectories(scratch.resolve("small"));
        Random random = new Random(20261213L);
        byte[] payload = new byte[SMALL_SIZE];
        random.nextBytes(payload);
        for (int index = 0; index < SMALL_FILES; index++) {
            Files.write(small.resolve("file-" + index + ".bin"), payload);
        }
        Files.write(scratch.resolve("large.bin"), new byte[LARGE_SIZE]);
        smallBytes = (long) SMALL_FILES * SMALL_SIZE;
        corpus = smallBytes + LARGE_SIZE;

        target = Files.createDirectories(Path.of(System.getProperty("psychopath.bench.target",
                "target/bench-destination")));
        record("target = " + target + " (" + (Volumes.remote(target) ? "remote" : "local") + ")");
        record("corpus = " + corpus + " bytes over " + (SMALL_FILES + 1) + " files");
    }

    @AfterAll
    static void finish() throws IOException {
        if (target == null) {
            return;
        }
        delete(scratch);
        // The benchmark only ever adds its own folders, so an empty target is left as it was found.
        try (var empty = Files.list(target)) {
            if (empty.findAny().isEmpty()) {
                Files.delete(target);
            }
        }
        Path report = Path.of(System.getProperty("psychopath.bench.report",
                "target/psychopath-transfer-benchmark.txt"));
        Files.createDirectories(report.getParent());
        try (PrintStream out = new PrintStream(report.toFile())) {
            lines.forEach(out::println);
        }
        lines.forEach(System.out::println);
    }

    /** Every variant, in one run, so the numbers sit next to each other. */
    @Test
    void variants() throws IOException {
        // A reference point: Files.copy is what CymaticScan does, one file after another.
        run("Files.copy loop", destination("copy-loop"), () -> {
            for (Path file : files()) {
                Files.copy(file, destination().resolve(file.getFileName()), StandardCopyOption.COPY_ATTRIBUTES,
                        StandardCopyOption.REPLACE_EXISTING);
            }
        });

        run("sequential loop", destination("plain-loop"), () -> {
            ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);
            for (Path file : files()) {
                copyOne(file, destination().resolve(file.getFileName()), buffer);
            }
        });

        run("engine (1 file)", destination("engine-one"), () -> engine(1));
        run("engine (4 files)", destination("engine-four"), () -> engine(4));
        run("engine (8 files)", destination("engine-eight"), () -> engine(8));
        run("engine (16 files)", destination("engine-sixteen"), () -> engine(16));
        run("engine (auto)", destination("engine-auto"), () -> {
            int[] reports = new int[1];
            long elapsed = time(() -> Transfer.of(Locator.directory(scratch)).to(Locator.directory(destination()))
                    .progress().to(ignored -> reports[0]++));
            record(String.format("   %s : %6.1f MB/s, %d progress reports", "engine", rate(corpus, elapsed),
                    reports[0]));
        });

        // What the classic stream gets now that it runs on the engine, without the caller changing a line.
        run("classic stream", destination("classic-track"), () -> {
            int[] reports = new int[1];
            long elapsed = time(() -> Locator.directory(scratch).trackCopyingTo(Locator.directory(destination()),
                    o -> o).to(ignored -> reports[0]++));
            record(String.format("   %s : %6.1f MB/s, %d progress reports", "track", rate(corpus, elapsed),
                    reports[0]));
        });

        // The same corpus without the one large file, to see what the pipeline contributes.
        run("engine small only", destination("engine-small"), () -> {
            int[] reports = new int[1];
            long elapsed = time(() -> Transfer.of(Locator.directory(scratch.resolve("small")))
                    .to(Locator.directory(destination())).parallel(8).progress().to(ignored -> reports[0]++));
            record(String.format("   %s : %6.1f MB/s over the small files only", "split", rate(smallBytes, elapsed)));
        });

        move();
    }

    private void engine(int parallel) throws IOException {
        int[] reports = new int[1];
        long elapsed = time(() -> Transfer.of(Locator.directory(scratch)).to(Locator.directory(destination()))
                .parallel(parallel).progress().to(ignored -> reports[0]++));
        record(String.format("   %s : %6.1f MB/s, %d progress reports", "engine", rate(corpus, elapsed), reports[0]));
        // One file at a time still has to stream a large file's bytes, not announce it once at the end.
        assert reports[0] > corpus / 1024 / 1024 / 4 : "the bar should move by bytes, saw " + reports[0];
    }

    /** A large file crossing stores must report bytes as it goes, not finish in one silent step. */
    private void move() throws IOException {
        Path local = scratch.resolve("move.bin");
        Files.write(local, new byte[LARGE_SIZE]);
        Path out = destination("move");
        try {
            int[] reports = new int[1];
            long elapsed = time(() -> Transfer.of(Locator.file(local)).to(Locator.directory(out)).move().parallel(4)
                    .progress().to(ignored -> reports[0]++));
            record(String.format("   %s : %6.1f MB/s, %d progress reports, source left = %s", "engine move",
                    rate(LARGE_SIZE, elapsed), reports[0], Files.exists(local)));
            assert reports[0] > 10 : "the bar must keep moving during a cross-store move, saw " + reports[0];
            assert Files.notExists(local) : "a move leaves nothing behind";
        } finally {
            Files.deleteIfExists(local);
            delete(out);
        }
    }

    // =======================================================
    // Plumbing
    // =======================================================
    private static Path current;

    private static Path destination(String name) throws IOException {
        return Files.createDirectories(target.resolve(name));
    }

    private static Path destination() {
        return current;
    }

    private static void run(String label, Path destination, ThrowingRunnable action) throws IOException {
        current = destination;
        long elapsed = time(action);
        record(String.format("%-18s : %6.1f MB/s", label, rate(corpus, elapsed)));
        delete(destination);
    }

    private static List<Path> files() throws IOException {
        List<Path> files = new ArrayList();
        try (var walk = Files.list(scratch.resolve("small"))) {
            walk.forEach(files::add);
        }
        files.add(scratch.resolve("large.bin"));

        return files;
    }

    private static void copyOne(Path source, Path destination, ByteBuffer buffer) throws IOException {
        try (FileChannel input = FileChannel.open(source, StandardOpenOption.READ);
                FileChannel output = FileChannel.open(destination, StandardOpenOption.WRITE, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
            while (true) {
                buffer.clear();
                if (input.read(buffer) < 0) {
                    break;
                }
                buffer.flip();
                while (buffer.hasRemaining()) {
                    output.write(buffer);
                }
            }
        }
    }

    private static long time(ThrowingRunnable action) throws IOException {
        long started = System.nanoTime();
        action.run();

        return System.nanoTime() - started;
    }

    private static double rate(long bytes, long nanos) {
        double seconds = nanos / 1_000_000_000.0;

        return seconds <= 0 ? 0 : bytes / 1024.0 / 1024.0 / seconds;
    }

    private static void record(String line) {
        lines.add(line);
    }

    private static void GC(Object unused) {
    }

    private static void delete(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (var walk = Files.walk(directory)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws IOException;
    }
}
