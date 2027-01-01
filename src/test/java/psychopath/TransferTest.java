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

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link Transfer}, the measured and byte-reporting copy and move engine.
 */
class TransferTest extends LocationTestHelper {

    /**
     * A snapshot of a {@link Progress} event, taken as it arrives. The tracked operations publish one
     * reused {@link Progress} (see {@code trackCopyingTo}), so a test which kept the object would read
     * the final state several times instead of the history.
     */
    private record Mark(int files, long done, long total, long remaining, String name, int inflight) {
    }

    private List<Mark> marks(Transfer transfer) {
        List<Mark> marks = new ArrayList();
        transfer.progress().to(progress -> marks.add(new Mark(progress.completedFiles(), progress.completedSize(),
                progress.totalSize, progress.remainingSize(), name(progress), progress.inflightFiles())));

        return marks;
    }

    private static String name(Progress progress) {
        return progress.location == null ? null : progress.location.name();
    }

    /** The bytes a directory holds, which is the number the engine promised to move. */
    private long bytes(Directory directory) {
        long[] total = new long[1];
        directory.walkFile().to(file -> total[0] += file.size());

        return total[0];
    }

    /** Every reported progress must be at least as far along as the one before it. */
    private void assertMonotonic(List<Mark> marks) {
        for (int index = 1; index < marks.size(); index++) {
            assert marks.get(index - 1).done() <= marks.get(index).done() : "progress went back : " + marks;
        }
    }

    @Test
    void copyFilesIntoDirectory() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "content of 1");
            $.file("2", "content of 2");
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).run();

        assert report.isComplete();
        assert report.transferred().size() == 2;
        assert out.file("In/1").text().trim().equals("content of 1");
        assert out.file("In/2").isPresent();
        assert in.file("1").isPresent();
    }

    @Test
    void totalsAreKnownBeforeTheFirstByte() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "content of 1");
            $.file("2", "content of 2");
            $.file("3", "content of 3");
        });
        Directory out = locateDirectory("Out");
        long total = bytes(in);

        List<Mark> marks = marks(Transfer.of(in).to(out));

        assert marks.get(0).total() == total;
        assert marks.get(0).files() == 0;
        assert marks.get(0).done() == 0;
        assert marks.get(0).remaining() == total;

        Mark last = marks.get(marks.size() - 1);
        assert last.files() == 3;
        assert last.done() == total;
        assert last.remaining() == 0;
    }

    @Test
    void progressAdvancesWhileOneBigFileMoves() {
        int size = 5 * 1024 * 1024;
        Directory in = locateDirectory("In", $ -> {
            $.file("big", "x".repeat(size));
        });
        Directory out = locateDirectory("Out");
        long total = bytes(in);

        List<Mark> marks = marks(Transfer.of(in).to(out));

        assert marks.size() > 2 : "a 5 MB file should be reported as it moves, but " + marks;
        assertMonotonic(marks);
        assert marks.get(marks.size() - 1).done() == total;
        assert out.file("In/big").size() == total;
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void largeLocalCopyKeepsAnExistingDestinationWhenCancelled(@TempDir Path directory) throws IOException {
        Path source = directory.resolve(".").resolve("large.bin");
        Path target = Files.writeString(directory.resolve("copy.bin"), "original");
        long size = 64L * 1024 * 1024;
        try (var output = Files.newByteChannel(source, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            output.position(size - 1);
            output.write(ByteBuffer.wrap(new byte[] {42}));
        }
        assert WindowsFileCopy.candidate(source, target, size);

        Transfer.Route route = new Transfer.Route(Locator.file(source), Locator.file(target));
        Transfer cancelled = Transfer.routes(List.of(route));
        cancelled.progress().to(progress -> {
            if (progress.completedFiles() == 0 && progress.completedSize() > 0) {
                cancelled.cancel();
            }
        });
        assert cancelled.result().cancelled();
        assert Files.readString(target).equals("original");

        Transfer successful = Transfer.routes(List.of(route));
        List<Mark> marks = marks(successful);
        assert successful.result().isComplete();
        assert marks.getLast().done() == size;
        assertMonotonic(marks);
        assert Files.mismatch(source, target) == -1;
        try (var files = Files.list(directory)) {
            assert files.count() == 2;
        }
    }

    @Test
    void cancellingACopyLeavesAnExistingDestinationUntouched(@TempDir Path directory) throws Exception {
        Path source = directory.resolve("source.bin");
        Path target = Files.writeString(directory.resolve("copy.bin"), "original");
        long size = 63L * 1024 * 1024;
        try (var output = Files.newByteChannel(source, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            output.position(size - 1);
            output.write(ByteBuffer.wrap(new byte[] {42}));
        }

        Transfer transfer = Transfer.routes(List.of(new Transfer.Route(Locator.file(source), Locator.file(target))));
        Thread canceller = cancelWhileStaging(transfer, directory);
        TransferReport report = transfer.run();
        canceller.join();

        assert report.cancelled();
        assert Files.readString(target).equals("original");
        try (var files = Files.list(directory)) {
            assert files.allMatch(path -> !path.getFileName().toString().startsWith(".psychopath-copy-")) : "staging left behind";
        }
    }

    @Test
    void cancellingACopyDoesNotLeaveANewPartialFile(@TempDir Path directory) throws Exception {
        Path source = directory.resolve("source.bin");
        Path target = directory.resolve("copy.bin");
        long size = 63L * 1024 * 1024;
        try (var output = Files.newByteChannel(source, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            output.position(size - 1);
            output.write(ByteBuffer.wrap(new byte[] {42}));
        }

        Transfer transfer = Transfer.routes(List.of(new Transfer.Route(Locator.file(source), Locator.file(target))));
        Thread canceller = cancelWhileWriting(transfer, target);
        TransferReport report = transfer.run();
        canceller.join();

        assert report.cancelled();
        assert Files.notExists(target);
        try (var files = Files.list(directory)) {
            assert files.count() == 1 : "only the source should remain";
        }
    }

    private static Thread cancelWhileWriting(Transfer transfer, Path target) {
        Thread canceller = new Thread(() -> {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (!transfer.isCancelled() && System.nanoTime() < deadline) {
                try {
                    if (Files.exists(target) && Files.size(target) > 0) {
                        transfer.cancel();
                        return;
                    }
                    Thread.sleep(1);
                } catch (IOException | InterruptedException e) {
                    return;
                }
            }
        }, "TransferTest-canceller");
        canceller.setDaemon(true);
        canceller.start();
        return canceller;
    }

    private static Thread cancelWhileStaging(Transfer transfer, Path directory) {
        Thread canceller = new Thread(() -> {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (!transfer.isCancelled() && System.nanoTime() < deadline) {
                try (var files = Files.list(directory)) {
                    boolean writing = files.filter(path -> path.getFileName().toString().startsWith(".psychopath-copy-"))
                            .anyMatch(path -> {
                                try {
                                    return Files.size(path) > 0;
                                } catch (IOException e) {
                                    return false;
                                }
                            });
                    if (writing) {
                        transfer.cancel();
                        return;
                    }
                    Thread.sleep(1);
                } catch (IOException | InterruptedException e) {
                    return;
                }
            }
        }, "TransferTest-canceller");
        canceller.setDaemon(true);
        canceller.start();
        return canceller;
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void unbufferedGateSerializesOneVolumeButNotAnother() throws IOException {
        long size = 64L * 1024 * 1024;
        List<Path> roots = new ArrayList<>();
        FileSystems.getDefault().getRootDirectories().forEach(roots::add);
        assert !roots.isEmpty();

        // The paths need not exist: candidacy is settled from the root, size and drive type alone.
        Path from = roots.get(0).resolve("psychopath-gate-large.bin");
        Path to = roots.get(0).resolve("psychopath-gate-large-copy.bin");
        assert WindowsFileCopy.candidate(from, to, size);

        Transfer.UnbufferedGate gate = new Transfer.UnbufferedGate(true);
        Semaphore first = gate.acquire(from, to, size, () -> false);
        assert first != null;

        // A second copy on the same volume cannot take the slot while the first holds it. The
        // stopped check turns the wait into a fast refusal instead of blocking this test.
        boolean refused = false;
        try {
            gate.acquire(from, to, size, () -> true);
        } catch (IOException e) {
            refused = true;
        }
        assert refused : "the same volume must serialize its unbuffered copies";

        if (roots.size() > 1) {
            Path otherFrom = roots.get(1).resolve("psychopath-gate-large.bin");
            Path otherTo = roots.get(1).resolve("psychopath-gate-large-copy.bin");
            if (WindowsFileCopy.candidate(otherFrom, otherTo, size)) {
                Semaphore other = gate.acquire(otherFrom, otherTo, size, () -> false);
                assert other != null : "another volume must not wait behind the first";
                gate.release(other);
            }
        }

        gate.release(first);
        Semaphore again = gate.acquire(from, to, size, () -> false);
        assert again != null : "releasing the slot must let the next copy on the volume in";
        gate.release(again);

        assert new Transfer.UnbufferedGate(false).acquire(from, to, size, () -> false) == null
                : "an explicit parallel count leaves the unbuffered copies unthrottled";
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void mixedLargeAndSmallCopiesFinishUnderAutomaticParallel(@TempDir Path directory) throws IOException {
        Path in = Files.createDirectories(directory.resolve("in"));
        Path out = directory.resolve("out");
        long size = 64L * 1024 * 1024;
        for (int index = 0; index < 2; index++) {
            try (var output = Files.newByteChannel(in.resolve("large" + index + ".bin"),
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                output.position(size - 1);
                output.write(ByteBuffer.wrap(new byte[] {(byte) (42 + index)}));
            }
        }
        for (int index = 0; index < 8; index++) {
            Files.writeString(in.resolve("small" + index + ".txt"), "small " + index);
        }

        // No parallel count stated: the batch keeps the automatic pool, the two large copies take
        // the unbuffered slot one after another, and the small files travel alongside them.
        TransferReport report = Transfer.of(Locator.directory(in)).to(Locator.directory(out))
                .adaptive(false)
                .run();

        assert report.isComplete() : report.failed();
        assert report.transferred().size() == 10;
        for (int index = 0; index < 2; index++) {
            assert Files.mismatch(in.resolve("large" + index + ".bin"),
                    out.resolve("in").resolve("large" + index + ".bin")) == -1;
        }
        assert Files.readString(out.resolve("in").resolve("small7.txt")).equals("small 7");
    }

    /**
     * A single file has nothing to run in parallel, so it goes across on one worker on the calling
     * thread. The totals and the final state must hold there as they do with a pool; how many steps the
     * bar takes between them depends on how slow the storage is, which
     * {@code TransferBenchmarkTest} measures against a share.
     */
    @Test
    void oneFileAtATimeStillAccountsForEveryByte() {
        int size = 8 * 1024 * 1024;
        Path here = Path.of(System.getProperty("java.io.tmpdir"), "psychopath-single-stream-" + System.nanoTime());
        try {
            Files.createDirectories(here.resolve("src"));
            Files.write(here.resolve("src/bulk.bin"), new byte[size]);
            Directory in = Locator.directory(here.resolve("src"));
            Directory out = Locator.directory(here.resolve("dst"));

            List<Mark> marks = marks(Transfer.of(in).to(out).parallel(1).adaptive(false));

            assert marks.size() >= 2 : "an opening and a closing event at least : " + marks;
            assertMonotonic(marks);
            assert marks.get(0).done() == 0;
            assert marks.get(marks.size() - 1).done() == size;
            // The classic allocation keeps the departure name, which lands the file under it.
            assert out.file("src/bulk.bin").size() == size;
        } catch (IOException e) {
            throw new AssertionError(e);
        } finally {
            try (var tree = Files.walk(here)) {
                for (Path path : tree.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            } catch (IOException ignored) {
                // A leftover scratch folder is not worth failing a test for.
            }
        }
    }

    @Test
    void parallelCopyMovesEveryFile() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 40; index++) {
                int number = index;
                $.file("file" + number, "value " + number);
                $.dir("sub" + number, () -> {
                    $.file("nested", "nested " + number);
                });
            }
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).parallel(8).adaptive(false).run();

        assert report.isComplete();
        assert report.transferred().size() == 80;
        assert out.file("In/file39").text().trim().equals("value 39");
        assert out.file("In/sub39/nested").text().trim().equals("nested 39");
        assert bytes(out) == bytes(in);
    }

    @Test
    void parallelCopyReportsEveryFileOnce() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 25; index++) {
                $.file("file" + index, "value " + index);
            }
        });
        Directory out = locateDirectory("Out");

        List<Mark> marks = marks(Transfer.of(in).to(out).parallel(6).adaptive(false));

        assert marks.get(marks.size() - 1).files() == 25;
        assert marks.get(marks.size() - 1).done() == marks.get(0).total();
        assertMonotonic(marks);
    }

    @Test
    void moveRemovesTheSourceTree() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
            $.dir("sub", () -> {
                $.file("2", "two");
            });
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).move().run();

        assert report.isComplete();
        assert out.file("In/1").isPresent();
        assert out.file("In/sub/2").isPresent();
        assert in.isAbsent();
    }

    @Test
    void theWholeTreeMovesByRenamingOnce() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
            $.file("2", "two");
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).move().run();

        // A rename of the directory is instant, so measuring it file by file would be a waste.
        assert report.transferred().size() == 1;
        assert out.directory("In").isPresent();
        assert in.isAbsent();
    }

    @Test
    void aNarrowedMoveIsNotRenamedAsATree() {
        Directory in = locateDirectory("In", $ -> {
            $.file("keep", "keep");
            $.file("drop", "drop");
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).move().option(o -> o.glob("**/keep")).run();

        assert report.transferred().size() == 1;
        assert out.file("In/keep").isPresent();
        assert in.file("drop").isPresent();
    }

    @Test
    void skipExistingLeavesTheDestinationAlone() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "new");
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("In", () -> {
                $.file("1", "old");
            });
        });

        long total = bytes(in);
        Transfer transfer = Transfer.of(in).to(out).option(o -> o.skipExisting());
        List<Mark> marks = marks(transfer);
        TransferReport report = transfer.result();

        assert report.skipped().size() == 1;
        assert report.transferred().isEmpty();
        assert out.file("In/1").text().trim().equals("old");
        assert marks.getLast().done() == total : "a skipped file is already complete, so its bytes move the bar";
        assert marks.getLast().remaining() == 0;
    }

    @Test
    void replaceExistingOverwritesTheDestination() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "new");
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("In", () -> {
                $.file("1", "old");
            });
        });

        TransferReport report = Transfer.of(in).to(out).option(o -> o.replaceExisting()).run();

        assert report.transferred().size() == 1;
        assert out.file("In/1").text().trim().equals("new");
    }

    @Test
    void anEmptyDirectoryIsDroppedLikeTheClassicOperations() {
        Directory in = locateDirectory("In", $ -> {
            $.dir("empty");
            $.file("1", "one");
        });
        Directory out = locateDirectory("Out");

        Transfer.of(in).to(out).run();

        assert out.file("In/1").isPresent();
        assert out.directory("In/empty").isAbsent();
    }

    @Test
    void keepingEmptyDirectoriesPreservesTheTree() {
        Directory in = locateDirectory("In", $ -> {
            $.dir("empty", () -> {
                $.dir("nested");
            });
            $.file("1", "one");
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).keepEmptyDirectories().run();

        assert report.isComplete();
        assert out.directory("In/empty/nested").isPresent();
        assert out.file("In/1").isPresent();
    }

    @Test
    void aMovedAwayDirectoryIsNotLeftBehind() {
        Directory in = locateDirectory("In", $ -> {
            $.dir("sub", () -> {
                $.file("1", "one");
            });
        });
        Directory out = locateDirectory("Out");

        Transfer.of(in).to(out).move().option(o -> o.glob("**/1")).run();

        assert out.file("In/sub/1").isPresent();
        assert in.isAbsent();
    }

    @Test
    void patternsSelectTheFiles() {
        Directory in = locateDirectory("In", $ -> {
            $.file("keep.png", "png");
            $.file("drop.jpg", "jpg");
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).option(o -> o.glob("**/*.png")).run();

        assert report.transferred().size() == 1;
        assert out.file("In/keep.png").isPresent();
        assert out.file("In/drop.jpg").isAbsent();
    }

    @Test
    void stripAllocatesWithoutTheDepartureName() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
        });
        Directory out = locateDirectory("Out");

        Transfer.of(in).to(out).option(o -> o.strip()).run();

        assert out.file("1").isPresent();
        assert out.directory("In").isAbsent();
    }

    @Test
    void allocateInPlacesTheFilesUnderARelativePath() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
        });
        Directory out = locateDirectory("Out");

        Transfer.of(in).to(out).option(o -> o.allocateIn("deep")).run();

        assert out.file("deep/In/1").isPresent();
    }

    @Test
    void syncRemovesWhatTheSourceDoesNotHave() {
        Directory in = locateDirectory("In", $ -> {
            $.file("keep", "keep");
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("In", () -> {
                $.file("keep", "old");
                $.file("stale", "stale");
            });
        });

        Transfer.of(in).to(out).move().option(o -> o.sync()).run();

        assert out.file("In/keep").isPresent();
        assert out.file("In/stale").isAbsent();
    }

    @Test
    void aSingleFileMovesIntoADirectory() {
        File in = locateFile("file", "value");
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).move().run();

        assert report.isComplete();
        assert out.file("file").text().trim().equals("value");
        assert in.isAbsent();
    }

    @Test
    void cancellingStopsTheTransferAndKeepsWhatArrived() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 20; index++) {
                $.file("file" + index, "x".repeat(1024 * 1024));
            }
        });
        Directory out = locateDirectory("Out");
        long total = bytes(in);
        Transfer transfer = Transfer.of(in).to(out).parallel(2).adaptive(false);

        List<Mark> marks = new ArrayList();
        transfer.progress().to(progress -> {
            marks.add(new Mark(progress.completedFiles(), progress.completedSize(), progress.totalSize,
                    progress.remainingSize(), name(progress), progress.inflightFiles()));
            if (marks.size() == 2) {
                transfer.cancel();
            }
        });
        long arrived = bytes(out);

        assert transfer.isCancelled();
        assert marks.get(0).total() == total;
        assertMonotonic(marks);
        assert arrived < total : "the transfer should not have finished";
        assert arrived >= marks.get(marks.size() - 1).done();
        assert out.walkFile().toCollection(new ArrayList<File>()).size() < 20;
    }

    /** A caller which is not part of the transfer, like a cancelled task, must be able to stop it. */
    @Test
    void aConditionOutsideTheTransferStopsIt() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 10; index++) {
                $.file("file" + index, "x".repeat(512 * 1024));
            }
        });
        Directory out = locateDirectory("Out");

        marks(Transfer.of(in).to(out).parallel(1).adaptive(false).stopWhen(() -> bytes(out) > 1024 * 1024));

        assert bytes(out) < bytes(in) : "the condition should have stopped it early";
        assert bytes(out) > 1024 * 1024;
    }

    /** A caller who wants to say "counting" during a long walk hears the running total here. */
    @Test
    void measuringAnnouncesWhatItHasFound() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 50; index++) {
                $.file("file" + index, "value " + index);
            }
        });
        Directory out = locateDirectory("Out");
        List<Integer> found = new ArrayList();

        TransferReport report = Transfer.of(in).to(out).measuring(found::add).run();

        assert report.isComplete();
        assert found.get(found.size() - 1) == 50;
        for (int index = 1; index < found.size(); index++) {
            assert found.get(index - 1) <= found.get(index) : "a count must not fall : " + found;
        }
    }

    @Test
    void cancellingDuringMeasurementStopsWalkingTheTree() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 100; index++) {
                $.file("file" + index, "value " + index);
            }
        });
        Directory out = locateDirectory("Out");
        Transfer transfer = Transfer.of(in).to(out);
        transfer.measuring(found -> {
            if (found > 0) {
                transfer.cancel();
            }
        });

        TransferReport report = transfer.run();

        assert report.cancelled();
        assert report.progress().totalFiles < 100 : "the walk should stop before visiting every file";
        assert report.transferred().isEmpty();
        assert out.file("In").isAbsent();
    }

    @Test
    void anAlreadyStoppedTransferDoesNotMeasureSources() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 10; index++) {
                $.file("file" + index, "value " + index);
            }
        });
        Directory out = locateDirectory("Out");
        AtomicInteger measured = new AtomicInteger();

        TransferReport report = Transfer.of(in).to(out).measuring(found -> measured.incrementAndGet())
                .stopWhen(() -> true).run();

        assert report.cancelled();
        assert measured.get() == 0;
        assert out.file("In").isAbsent();
    }

    @Test
    void cancellingManySmallFilesStopsWithoutDrainingTheQueue() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 200; index++) {
                $.file("file" + index, "value " + index);
            }
        });
        Directory out = locateDirectory("Out");
        Transfer transfer = Transfer.of(in).to(out).parallel(4).adaptive(false);
        AtomicInteger afterCancel = new AtomicInteger();
        boolean[] cancelled = new boolean[1];
        transfer.progress().to(progress -> {
            if (cancelled[0]) {
                afterCancel.incrementAndGet();
            } else if (progress.completedFiles() >= 5) {
                cancelled[0] = true;
                transfer.cancel();
            }
        });

        assert transfer.isCancelled();
        assert afterCancel.get() < 50 : "cancelling must not drain queued files : " + afterCancel.get();
        assert out.walkFile().toCollection(new ArrayList<File>()).size() < 200;
    }

    /** A name already taken is a fact, not a stutter: waiting will not change the answer. */
    @Test
    void aPermanentRefusalIsNotWaitedOut() {
        File in = locateFile("In", "new");
        Directory out = locateDirectory("Out", $ -> {
            $.file("In", "old");
        });
        long started = System.nanoTime();

        TransferReport report = Transfer.of(in).to(out).option(o -> o.stopExisting()).retry(4).run();
        long elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assert report.failed().size() == 1 : String.valueOf(report.failed());
        // Four waits of 200, 400, 800 and 1600 ms would have been several seconds.
        assert elapsed < 1000 : "a permanent refusal should not be waited out, took " + elapsed + "ms";
    }

    /** Turning retries on must not make the totals lie about a transfer which never needed them. */
    @Test
    void retriesLeaveTheTotalsHonest() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 6; index++) {
                $.file("file" + index, "value " + index);
            }
        });
        Directory out = locateDirectory("Out");
        long total = bytes(in);

        List<Mark> marks = marks(Transfer.of(in).to(out).retry(2).parallel(4).adaptive(false));

        assert marks.get(marks.size() - 1).done() == total;
        assertMonotonic(marks);
        assert marks.stream().allMatch(mark -> mark.done() <= mark.total()) : marks;
    }

    /**
     * A file which fails halfway is tried again from the start, so the bytes it had already written
     * have to be taken back. Without that the bar would end up further along than the total it promised.
     */
    @Test
    void aRetriedFileDoesNotCountItsBytesTwice() throws Exception {
        Directory in = locateDirectory("In", $ -> {
            $.file("bulk.bin", "x".repeat(32 * 1024 * 1024));
        });
        Directory out = locateDirectory("Out");
        long total = bytes(in);
        Thread cutter = new Thread(() -> {
            try {
                Thread.sleep(20);
                Files.deleteIfExists(in.file("bulk.bin").path);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // A source which refuses to be removed simply means the copy finishes, which is fine.
            }
        }, "ArchiveTransferTest-cutter");
        cutter.setDaemon(true);
        cutter.start();

        List<Mark> marks = marks(Transfer.of(in).to(out).retry(3).parallel(1).adaptive(false));
        cutter.join(2_000);

        assert marks.stream().allMatch(mark -> mark.done() <= mark.total()) : "the bar outran the total : " + marks;
        assert marks.get(marks.size() - 1).done() <= total;
        assert MonotonicOk(marks);
    }

    private static boolean MonotonicOk(List<Mark> marks) {
        for (int index = 1; index < marks.size(); index++) {
            if (marks.get(index - 1).done() > marks.get(index).done()) {
                return false;
            }
        }

        return true;
    }

    /**
     * A bar which moves without saying what it is moving is not much help, and on a file big enough to
     * take minutes nothing has completed yet to name.
     */
    @Test
    void aFileIsNamedWhileItIsStillMoving() {
        Directory in = locateDirectory("In", $ -> {
            $.file("big.bin", "x".repeat(6 * 1024 * 1024));
        });
        Directory out = locateDirectory("Out");

        List<Mark> marks = marks(Transfer.of(in).to(out).parallel(1).adaptive(false));

        assert marks.size() > 1 : "the transfer should have been watched as it went : " + marks;
        assert marks.stream().skip(1).anyMatch(mark -> mark.name() != null && mark.files() == 0)
                : "a name should arrive before the file finishes : " + marks;
        // The bar can say something is happening even while nothing has finished.
        assert marks.stream().anyMatch(mark -> mark.inflight() == 1 && mark.files() == 0) : marks;
        assert marks.get(marks.size() - 1).name().equals("big.bin");
        assert marks.get(marks.size() - 1).inflight() == 0;
    }

    /** Several files at once are counted as in progress, which is what a moving bar needs to say. */
    /** With several files moving, the one named is the one which has been at it longest. */
    @Test
    void theLongestRunningFileKeepsTheName() {
        Directory in = locateDirectory("In", $ -> {
            $.file("big.bin", "x".repeat(16 * 1024 * 1024));
            $.file("quick.bin", "x".repeat(64 * 1024));
        });
        Directory out = locateDirectory("Out");

        List<Mark> marks = marks(Transfer.of(in).to(out).parallel(2).adaptive(false));

        // Once the short one has landed, naming it would suggest the transfer is finished with it.
        assert marks.stream().anyMatch(mark -> mark.files() >= 1 && "big.bin".equals(mark.name()))
                : "the slow file should stay named while it moves : " + marks;
        assert marks.get(marks.size() - 1).files() == 2;
    }

    @Test
    void filesInFlightAreCounted() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 6; index++) {
                $.file("file" + index, "x".repeat(1024 * 1024));
            }
        });
        Directory out = locateDirectory("Out");

        List<Mark> marks = marks(Transfer.of(in).to(out).parallel(4).adaptive(false));

        assert marks.stream().anyMatch(mark -> mark.inflight() > 1) : "four at once should show : " + marks;
        assert marks.stream().allMatch(mark -> mark.inflight() + mark.files() <= mark.total()) : marks;
        assert marks.get(marks.size() - 1).inflight() == 0;
        assert marks.get(marks.size() - 1).files() == 6;
    }

    /** A watcher expanding the details wants each file, not only the running total. */
    @Test
    void unitsTellEachFileApart() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 5; index++) {
                $.file("file" + index, "x".repeat(256 * 1024));
            }
        });
        Directory out = locateDirectory("Out");
        long total = bytes(in);
        List<Integer> moving = new ArrayList();
        List<Integer> settled = new ArrayList();

        Transfer transfer = Transfer.of(in).to(out).parallel(2).adaptive(false);
        transfer.progress().to(progress -> {
            List<Transfer.Unit> units = transfer.units();
            moving.add((int) units.stream().filter(Transfer.Unit::isMoving).count());
            settled.add((int) units.stream().filter(unit -> unit.state() != Transfer.Unit.State.QUEUED
                    && unit.state() != Transfer.Unit.State.RUNNING).count());
        });

        List<Transfer.Unit> units = transfer.units();
        assert units.size() == 5;
        assert units.stream().allMatch(unit -> unit.state() == Transfer.Unit.State.DONE) : units.toString();
        assert units.stream().mapToLong(Transfer.Unit::size).sum() == total;
        assert units.stream().allMatch(unit -> unit.percent() == 100) : units.toString();
        assert units.stream().map(unit -> unit.target().toString()).allMatch(path -> path.contains("In")) : units
                .toString();
        assert !moving.isEmpty();
        assert settled.get(settled.size() - 1) == 5;
    }

    @Test
    void unitsSnapshotCapsEachStateWhileReportingTheWholeTransfer() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 40; index++) {
                $.file("file" + index, "value " + index);
            }
        });
        Directory out = locateDirectory("Out");
        Transfer transfer = Transfer.of(in).to(out);
        transfer.run();

        Transfer.Units snapshot = transfer.units(5);

        assert snapshot.total() == 40;
        assert snapshot.done() == 40;
        assert snapshot.skipped() == 0;
        assert snapshot.units().size() == 5 : "only a bounded sample should be built";
        assert snapshot.units().stream().allMatch(unit -> unit.state() == Transfer.Unit.State.DONE);
    }

    @Test
    void unitsSnapshotCountsSkippedFilesSeparatelyFromDone() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 10; index++) {
                $.file("file" + index, "value " + index);
            }
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("In", () -> {
                $.file("file0", "old");
                $.file("file1", "old");
                $.file("file2", "old");
            });
        });
        Transfer transfer = Transfer.of(in).to(out).option(o -> o.skipExisting());
        transfer.run();

        Transfer.Units snapshot = transfer.units(32);

        assert snapshot.total() == 10;
        assert snapshot.done() == 7;
        assert snapshot.skipped() == 3;
    }

    /** A file which could not be sent is visible on its own line, not lost in the total. */
    @Test
    void aFailedFileShowsAsFailed() {
        Directory in = locateDirectory("In", $ -> {
            $.file("ok.txt", "fine");
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("ok.txt", () -> {
                $.file("in-the-way", "blocker");
            });
        });
        Transfer transfer = Transfer.of(in).to(out).parallel(1).adaptive(false)
                .option(o -> o.stopExisting().strip());

        TransferReport report = transfer.run();

        assert !report.failed().isEmpty() : "the blocked name should not pass";
        assert transfer.units().stream().anyMatch(unit -> unit.state() == Transfer.Unit.State.FAILED) : transfer
                .units().toString();
    }

    @Test
    void aTransferOfNothingIsANoop() {
        Directory in = locateDirectory("In");
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).run();

        assert report.isComplete();
        assert report.transferred().isEmpty();
    }

    @Test
    void anAbsentSourceIsIgnored() {
        Directory in = locateAbsentDirectory("In");
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).run();

        assert report.transferred().isEmpty();
        assert report.failed().isEmpty();
    }

    @Test
    void copyingToAnAbsentDirectoryCreatesIt() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
        });
        Directory out = locateAbsentDirectory("absent/deep/Out");

        TransferReport report = Transfer.of(in).to(out).run();

        assert report.isComplete();
        assert out.file("In/1").isPresent();
    }

    /**
     * The engine must not change where a byte lands: a copy it makes is the copy the classic
     * operations would have made.
     */
    @Test
    void theEngineCopiesWhatTheClassicOperationsCopy() {
        Directory in = locateDirectory("In", $ -> {
            $.file("a", "alpha");
            $.file("b", "beta");
            $.dir("deep", () -> {
                $.file("c", "gamma");
                $.dir("deeper", () -> {
                    $.file("d", "delta");
                });
            });
        });
        Directory byHand = locateDirectory("ByHand");
        Directory byEngine = locateDirectory("ByEngine");

        in.copyTo(byHand, o -> o.glob("**").strip());
        Transfer.of(in).to(byEngine).option(o -> o.glob("**").strip()).parallel(4).adaptive(false).run();

        assert match(byEngine, $ -> {
            $.file("a", "alpha");
            $.file("b", "beta");
            $.dir("deep", () -> {
                $.file("c", "gamma");
                $.dir("deeper", () -> {
                    $.file("d", "delta");
                });
            });
        });
        assert bytes(byHand) == bytes(byEngine);
    }

    /** A move by the engine leaves the same tree behind as a move by {@code Files.walkFileTree}. */
    @Test
    void theEngineMovesWhatTheClassicOperationsMove() {
        Directory in = locateDirectory("In", $ -> {
            $.file("a", "alpha");
            $.dir("deep", () -> {
                $.file("c", "gamma");
            });
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).move().parallel(4).adaptive(false).run();

        assert report.isComplete();
        assert match(out, $ -> {
            $.dir("In", () -> {
                $.file("a", "alpha");
                $.dir("deep", () -> {
                    $.file("c", "gamma");
                });
            });
        });
        assert in.isAbsent();
    }

    @Test
    void severalSourcesTravelTogether() {
        Directory one = locateDirectory("One", $ -> {
            $.file("a", "alpha");
        });
        Directory two = locateDirectory("Two", $ -> {
            $.file("b", "beta");
            $.dir("nested", () -> {
                $.file("c", "gamma");
            });
        });
        File three = locateFile("Three", "extra");
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(one, two, three).to(out).parallel(4).adaptive(false).run();

        assert report.isComplete();
        assert report.transferred().size() == 4;
        assert out.file("One/a").isPresent();
        assert out.file("Two/nested/c").isPresent();
        assert out.file("Three").isPresent();
    }

    @Test
    void aMoveOfSeveralSourcesEmitsEveryFile() {
        Directory one = locateDirectory("One", $ -> {
            $.file("a", "alpha");
            $.file("b", "beta");
        });
        File two = locateFile("Two", "extra");
        Directory out = locateDirectory("Out");

        List<Mark> marks = marks(Transfer.of(one, two).to(out).move());

        assert marks.get(0).files() == 0;
        assert marks.get(marks.size() - 1).files() == 3;
        assert marks.get(marks.size() - 1).done() == marks.get(0).total();
        assert one.isAbsent();
        assert two.isAbsent();
    }

    /** A planned folder whose name is taken by a file is made room for, not refused. */
    @Test
    void aFileInTheWayOfAPlannedFolderIsClearedWhenReplacing() {
        Directory in = locateDirectory("In", $ -> {
            $.dir("blocker", () -> {
                $.file("nested", "nested");
            });
        });
        Directory out = locateDirectory("Out", $ -> {
            $.file("blocker", "a file where a folder wants to be");
        });

        Transfer transfer = Transfer.routes(new Transfer.Route(in.directory("blocker"), out.directory("blocker")))
                .option(o -> o.replaceExisting());
        TransferReport report = transfer.run();

        assert report.isComplete() : String.valueOf(report.failed());
        assert out.file("blocker/nested").text().trim().equals("nested");
        assert transfer.result() == report;
    }

    @Test
    void aRouteNamesExactlyWhereEachSourceBecomes() {
        Directory in = locateDirectory("In", $ -> {
            $.file("photo.png", "png");
            $.dir("clip", () -> {
                $.file("note.txt", "note");
            });
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.routes(new Transfer.Route(in.file("photo.png"), out.file("renamed.png")),
                new Transfer.Route(in.directory("clip"), out.directory("kept"))).parallel(1).run();

        assert report.isComplete() : String.valueOf(report.failed());
        assert out.file("renamed.png").text().trim().equals("png");
        assert out.file("kept/note.txt").text().trim().equals("note");
        assert in.file("photo.png").isPresent();
    }

    @Test
    void aMovedTreeFollowsItsRoute() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
            $.file("2", "two");
            $.dir("gap");
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.routes(new Transfer.Route(in, out.directory("renamed"))).move()
                .keepEmptyDirectories().run();

        assert report.isComplete();
        assert out.file("renamed/1").isPresent();
        assert out.file("renamed/2").isPresent();
        assert out.directory("renamed/gap").isPresent();
        assert in.isAbsent();
    }

    /** A planner may send one file to a new name and another to a different folder in one call. */
    @Test
    void routesCanSpreadSourcesAcrossDestinations() {
        File one = locateFile("One", "first");
        File two = locateFile("Two", "second");
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.routes(new Transfer.Route(one, out.file("first copy.txt")),
                new Transfer.Route(two, out.directory("elsewhere").file("second copy.txt"))).parallel(4).adaptive(false)
                        .run();

        assert report.isComplete();
        assert report.transferred().size() == 2;
        assert out.file("first copy.txt").isPresent();
        assert out.file("elsewhere/second copy.txt").text().trim().equals("second");
        assert one.isPresent();
    }

    /** A planned move which fits in one rename must not be measured file by file first. */
    @Test
    void aPlannedMoveStillUsesTheRenameFastPath() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 30; index++) {
                $.file("file" + index, "value " + index);
            }
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.routes(new Transfer.Route(in, out.directory("moved"))).move().run();

        assert report.isComplete();
        assert report.transferred().size() == 1;
        assert out.directory("moved/file29").isPresent();
        assert in.isAbsent();
    }

    @Test
    void aRouteOntoAnExistingNameFollowsTheExistingMode() {
        File in = locateFile("In", "new");
        Directory out = locateDirectory("Out", $ -> {
            $.file("taken", "old");
        });

        TransferReport skipped = Transfer.routes(new Transfer.Route(in, out.file("taken"))).option(o -> o.skipExisting())
                .run();
        assert out.file("taken").text().trim().equals("old");
        assert skipped.skipped().size() == 1;

        TransferReport replaced = Transfer.routes(new Transfer.Route(in, out.file("taken"))).option(o -> o.replaceExisting())
                .run();
        assert out.file("taken").text().trim().equals("new");
        assert replaced.transferred().size() == 1;
    }

    // =======================================================
    // Factory and builder contracts
    // =======================================================
    @Test
    void factoriesRejectMissingSources() {
        assertThrows(IllegalArgumentException.class, () -> Transfer.of(new Location[0]));
        assertThrows(IllegalArgumentException.class, () -> Transfer.of(List.<Location> of()));
        assertThrows(IllegalArgumentException.class, () -> Transfer.of((java.util.Collection<Location>) null));
        assertThrows(IllegalArgumentException.class, () -> Transfer.routes(new Transfer.Route[0]));
        assertThrows(IllegalArgumentException.class,
                () -> Transfer.routes((java.util.Collection<Transfer.Route>) null));
    }

    @Test
    void aDestinationIsRequiredWhenARouteHasNone() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
        });

        assertThrows(IllegalStateException.class, () -> Transfer.of(in).run());
        assertThrows(IllegalStateException.class, () -> Transfer.routes(new Transfer.Route(in, null)).run());
    }

    @Test
    void destinationMustNotBeNull() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
        });

        assertThrows(IllegalArgumentException.class, () -> Transfer.of(in).to(null));
    }

    @Test
    void nullSettersFallBackToSensibleDefaults() {
        File in = locateFile("In", "value");
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(List.of(in))
                .to(out)
                .mode(null)
                .option(null)
                .measuring(null)
                .stopWhen(null)
                .parallel(-3)
                .retry(-3)
                .run();

        assert report.isComplete() : String.valueOf(report.failed());
        assert out.file("In").text().trim().equals("value");
        assert in.isPresent() : "a null mode is a copy, not a move";
    }

    @Test
    void explicitCopyModeKeepsTheSource() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).mode(Transfer.Mode.COPY).parallel(1).run();

        assert report.isComplete();
        assert out.file("In/1").isPresent();
        assert in.file("1").isPresent();
    }

    @Test
    void cancelIsIdempotentAndAnAlreadyCancelledRunDoesNothing() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
        });
        Directory out = locateDirectory("Out");
        Transfer transfer = Transfer.of(in).to(out);

        assert !transfer.isCancelled();
        assert transfer.cancel() : "the first cancellation changes the state";
        assert !transfer.cancel() : "a second cancellation is a no-op";
        assert transfer.isCancelled();

        TransferReport report = transfer.run();

        assert report.cancelled();
        assert !report.isComplete();
        assert report.transferred().isEmpty();
        assert report.skipped().isEmpty();
        assert report.failed().isEmpty();
        assert report.progress().totalFiles == 0;
        assert report.progress().totalSize == 0;
        assert out.file("In").isAbsent();
    }

    @Test
    void resultIsNullUntilTheTransferFinishes() {
        File in = locateFile("In", "value");
        Directory out = locateDirectory("Out");
        Transfer transfer = Transfer.of(in).to(out);

        assert transfer.result() == null;

        TransferReport report = transfer.run();

        assert transfer.result() == report;
        assert report.isComplete();
    }

    // =======================================================
    // Streams
    // =======================================================
    @Test
    void reportStreamEmitsExactlyOneReportAndCompletes() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
            $.file("2", "two");
        });
        Directory out = locateDirectory("Out");
        Transfer transfer = Transfer.of(in).to(out);
        List<TransferReport> reports = new ArrayList();
        List<Throwable> errors = new ArrayList();
        boolean[] completed = new boolean[1];

        transfer.report().to(reports::add, errors::add, () -> completed[0] = true);

        assert errors.isEmpty() : String.valueOf(errors);
        assert completed[0];
        assert reports.size() == 1;
        assert reports.get(0).isComplete();
        assert reports.get(0) == transfer.result();
        assert out.file("In/1").isPresent();
        assert out.file("In/2").isPresent();
    }

    @Test
    void progressStreamCompletesWithTheFinalState() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
            $.file("2", "two");
            $.file("3", "three");
        });
        Directory out = locateDirectory("Out");
        long total = bytes(in);
        Transfer transfer = Transfer.of(in).to(out).parallel(2).adaptive(false);
        List<Mark> marks = new ArrayList();
        List<Throwable> errors = new ArrayList();
        boolean[] completed = new boolean[1];

        transfer.progress().to(progress -> marks.add(new Mark(progress.completedFiles(), progress.completedSize(),
                progress.totalSize, progress.remainingSize(), name(progress), progress.inflightFiles())), errors::add,
                () -> completed[0] = true);

        assert errors.isEmpty() : String.valueOf(errors);
        assert completed[0];
        assert marks.size() >= 2;
        assert marks.get(0).files() == 0;
        assert marks.get(0).total() == total;
        assert marks.get(marks.size() - 1).files() == 3;
        assert marks.get(marks.size() - 1).done() == total;
        assertMonotonic(marks);

        Progress last = transfer.result().progress();
        assert last.totalFiles == 3;
        assert last.completedFiles() == 3;
        assert last.totalSize == total;
        assert last.completedSize() == total;
        assert last.remainingFiles() == 0;
        assert last.remainingSize() == 0;
        assert last.rateByFiles() == 100;
        assert last.rateBySize() == 100;
        assert last.elapsedTime() > 0;
        assert last.remainingTime() == 0;
    }

    @Test
    void disposingProgressSubscriptionStopsTheTransfer() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 20; index++) {
                $.file("file" + index, "x".repeat(1024 * 1024));
            }
        });
        Directory out = locateDirectory("Out");
        Transfer transfer = Transfer.of(in).to(out).parallel(1).adaptive(false);
        List<Mark> marks = new ArrayList();

        transfer.progress().take(1).to(progress -> marks.add(new Mark(progress.completedFiles(),
                progress.completedSize(), progress.totalSize, progress.remainingSize(), name(progress),
                progress.inflightFiles())));

        assert transfer.isCancelled();
        assert marks.size() == 1;
        assert transfer.result() != null;
        assert transfer.result().cancelled();
        assert out.file("In/file0").isAbsent() : "disposal must stop before moving the first file";
    }

    @Test
    void locationsStreamAnnouncesEveryFileAndCompletes() {
        Directory in = locateDirectory("In", $ -> {
            $.file("a", "alpha");
            $.file("b", "beta");
            $.file("c", "gamma");
        });
        Directory out = locateDirectory("Out");
        Transfer transfer = Transfer.of(in).to(out).parallel(1);
        List<String> names = new ArrayList();
        List<Throwable> errors = new ArrayList();
        boolean[] completed = new boolean[1];

        transfer.locations().to(location -> names.add(location.name()), errors::add, () -> completed[0] = true);

        assert errors.isEmpty() : String.valueOf(errors);
        assert completed[0];
        assert names.size() == 3;
        assert names.containsAll(List.of("a", "b", "c"));
        assert transfer.result().isComplete();
        assert out.file("In/a").isPresent();
        assert out.file("In/b").isPresent();
        assert out.file("In/c").isPresent();
    }

    @Test
    void locationsStreamAnnouncesSkippedFilesInClassicMode() {
        Directory in = locateDirectory("In", $ -> {
            $.file("a", "new-a");
            $.file("b", "new-b");
            $.file("c", "new-c");
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("In", () -> {
                $.file("b", "old-b");
            });
        });
        Transfer transfer = Transfer.of(in).to(out).option(o -> o.skipExisting().parallel(1)).classic();
        List<String> names = new ArrayList();
        List<Throwable> errors = new ArrayList();
        boolean[] completed = new boolean[1];

        transfer.locations().to(location -> names.add(location.name()), errors::add, () -> completed[0] = true);

        assert errors.isEmpty() : String.valueOf(errors);
        assert completed[0];
        assert names.size() == 3 : "a skipped file is still announced : " + names;
        assert names.containsAll(List.of("a", "b", "c"));
        assert transfer.result().skipped().size() == 1;
        assert transfer.result().transferred().size() == 2;
        assert out.file("In/b").text().trim().equals("old-b");
    }

    @Test
    void locationsStreamEndsInErrorAtAFailedFile() {
        File in = locateFile("In", "new");
        Directory out = locateDirectory("Out", $ -> {
            $.file("In", "old");
        });
        Transfer transfer = Transfer.of(in).to(out).option(o -> o.stopExisting());
        List<Location> announced = new ArrayList();
        List<Throwable> errors = new ArrayList();
        boolean[] completed = new boolean[1];

        transfer.locations().to(announced::add, errors::add, () -> completed[0] = true);

        assert !completed[0];
        assert errors.size() == 1;
        assert errors.get(0) instanceof java.nio.file.FileAlreadyExistsException : String.valueOf(errors.get(0));
        assert announced.size() == 1;
        assert transfer.result().failed().size() == 1;
        assert out.file("In").text().trim().equals("old");
    }

    @Test
    void streamsReportAMissingDestinationAsAnError() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
        });
        List<Throwable> progressErrors = new ArrayList();
        List<Throwable> reportErrors = new ArrayList();
        boolean[] completed = new boolean[2];

        Transfer.of(in).progress().to(progress -> {
        }, progressErrors::add, () -> completed[0] = true);
        Transfer.of(in).report().to(report -> {
        }, reportErrors::add, () -> completed[1] = true);

        assert progressErrors.size() == 1;
        assert progressErrors.get(0) instanceof IllegalStateException;
        assert reportErrors.size() == 1;
        assert reportErrors.get(0) instanceof IllegalStateException;
        assert !completed[0];
        assert !completed[1];
    }

    // =======================================================
    // Classic behavior
    // =======================================================
    @Test
    void classicMoveWalksEveryFileInsteadOfRenamingTheTree() {
        Directory in = locateDirectory("In", $ -> {
            $.file("a", "alpha");
            $.file("b", "beta");
            $.file("c", "gamma");
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).move().classic().run();

        assert report.isComplete();
        assert report.transferred().size() == 3 : "classic mode announces each file instead of one tree";
        assert out.file("In/a").isPresent();
        assert out.file("In/b").isPresent();
        assert out.file("In/c").isPresent();
        assert in.isAbsent();
    }

    @Test
    void classicStopsAtTheFirstFailure() {
        Directory in = locateDirectory("In", $ -> {
            $.file("a", "new");
            $.file("b", "new");
            $.file("c", "new");
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("In", () -> {
                $.file("a", "old");
                $.file("b", "old");
                $.file("c", "old");
            });
        });

        TransferReport report = Transfer.of(in).to(out).classic().option(o -> o.stopExisting().parallel(1)).run();

        assert report.cancelled();
        assert report.failed().size() == 1 : String.valueOf(report.failed());
        assert report.transferred().isEmpty();
        assert report.skipped().isEmpty();
    }

    @Test
    void withoutClassicEveryFailureIsCollectedAndTheTransferFinishes() {
        Directory in = locateDirectory("In", $ -> {
            $.file("a", "new");
            $.file("b", "new");
            $.file("c", "new");
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("In", () -> {
                $.file("a", "old");
                $.file("b", "old");
                $.file("c", "old");
            });
        });

        TransferReport report = Transfer.of(in).to(out).option(o -> o.stopExisting().parallel(1)).run();

        assert !report.cancelled();
        assert !report.isComplete();
        assert report.failed().size() == 3 : String.valueOf(report.failed());
        assert report.retryable().size() == 3;
        assert report.retryable().containsAll(List.of(in.file("a"), in.file("b"), in.file("c")));
        assert report.toString().equals("TransferReport[0 transferred, 0 skipped, 3 failed]");
        assert out.file("In/a").text().trim().equals("old");
    }

    // =======================================================
    // Selection options
    // =======================================================
    @Test
    void takeFilterSelectsMatchingFiles() {
        Directory in = locateDirectory("In", $ -> {
            $.file("keep.txt", "text");
            $.file("drop.log", "log");
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out)
                .option(o -> o.take((path, attrs) -> path.toString().endsWith(".txt")))
                .run();

        assert report.isComplete();
        assert report.transferred().size() == 1;
        assert out.file("In/keep.txt").isPresent();
        assert out.file("In/drop.log").isAbsent();
    }

    @Test
    void excludePatternsSkipFilesAndWholeDirectories() {
        Directory in = locateDirectory("In", $ -> {
            $.file("keep.txt", "keep");
            $.file("drop.log", "drop");
            $.dir("skip", () -> {
                $.file("inner.txt", "inner");
            });
            $.dir("kept", () -> {
                $.file("other.txt", "other");
            });
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out)
                .option(o -> o.glob("**", "!**/*.log", "!**/skip/**"))
                .run();

        assert report.isComplete();
        assert out.file("In/keep.txt").isPresent();
        assert out.file("In/kept/other.txt").isPresent();
        assert out.file("In/drop.log").isAbsent();
        assert out.directory("In/skip").isAbsent();
        assert report.transferred().size() == 2;
    }

    @Test
    void depthLimitsHowDeepTheTreeIsWalked() {
        Directory in = locateDirectory("In", $ -> {
            $.file("top.txt", "top");
            $.dir("sub", () -> {
                $.file("inner.txt", "inner");
            });
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).option(o -> o.depth(1)).run();

        assert report.isComplete();
        assert out.file("In/top.txt").isPresent();
        assert out.file("In/sub/inner.txt").isAbsent();
        assert report.transferred().size() == 1;
    }

    @Test
    void doubleStripFlattensOneMoreLevel() {
        Directory in = locateDirectory("In", $ -> {
            $.dir("sub", () -> {
                $.file("file", "value");
            });
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).option(o -> o.strip().strip()).run();

        assert report.isComplete();
        assert out.file("file").text().trim().equals("value");
        assert out.directory("sub").isAbsent();
        assert out.directory("In").isAbsent();
    }

    // =======================================================
    // Existing-file modes
    // =======================================================
    @Test
    void skipExistingInMoveLeavesBothSidesAlone() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "new");
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("In", () -> {
                $.file("1", "old");
            });
        });

        TransferReport report = Transfer.of(in).to(out).move().option(o -> o.skipExisting()).run();

        assert report.isComplete();
        assert report.skipped().size() == 1;
        assert report.transferred().isEmpty();
        assert in.file("1").text().trim().equals("new");
        assert out.file("In/1").text().trim().equals("old");
    }

    @Test
    void replaceOldOnlyOverwritesWhenTheSourceIsNewer() {
        Instant older = Instant.parse("2020-01-01T00:00:00Z");
        Instant newer = Instant.parse("2021-01-01T00:00:00Z");
        File olderSource = locateFile("olderSource", older, "new-from-older");
        File newerSource = locateFile("newerSource", newer, "new-from-newer");
        Directory out = locateDirectory("Out", $ -> {
            $.file("olderTarget", "old-target");
            $.file("newerTarget", "old-target");
        });
        out.file("olderTarget").lastModifiedTime(newer);
        out.file("newerTarget").lastModifiedTime(older);

        TransferReport report = Transfer.routes(new Transfer.Route(olderSource, out.file("olderTarget")),
                new Transfer.Route(newerSource, out.file("newerTarget"))).option(o -> o.replaceOld()).parallel(1).run();

        assert report.isComplete();
        assert report.skipped().size() == 1 : String.valueOf(report.skipped());
        assert report.transferred().size() == 1;
        assert out.file("olderTarget").text().trim().equals("old-target");
        assert out.file("newerTarget").text().trim().equals("new-from-newer");
    }

    @Test
    void replaceDifferentComparesSizeAndTimestamp() throws IOException {
        Instant same = Instant.parse("2022-01-01T00:00:00Z");
        Instant later = Instant.parse("2023-01-01T00:00:00Z");
        File sameSource = locateFile("sameSource", same, "new!");
        File changedSource = locateFile("changedSource", later, "brand new");
        Directory out = locateDirectory("Out", $ -> {
            $.file("sameTarget", "old!");
            $.file("changedTarget", "old");
        });
        Files.writeString(out.file("sameTarget").path, "old!");
        Files.writeString(out.file("changedTarget").path, "old");
        out.file("sameTarget").lastModifiedTime(same);
        out.file("changedTarget").lastModifiedTime(same);

        TransferReport report = Transfer.routes(new Transfer.Route(sameSource, out.file("sameTarget")),
                new Transfer.Route(changedSource, out.file("changedTarget"))).option(o -> o.replaceDifferent())
                .parallel(1).run();

        assert report.isComplete();
        assert report.skipped().size() == 1 : String.valueOf(report.skipped());
        assert report.transferred().size() == 1;
        assert out.file("sameTarget").text().trim().equals("old!") : "same size and timestamp is not different";
        assert out.file("changedTarget").text().trim().equals("brand new");
    }

    @Test
    void stopExistingCollectsTheFailureAndContinuesWithTheRest() {
        Directory in = locateDirectory("In", $ -> {
            $.file("a", "new-a");
            $.file("b", "new-b");
            $.file("c", "new-c");
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("In", () -> {
                $.file("b", "old-b");
            });
        });

        TransferReport report = Transfer.of(in).to(out).option(o -> o.stopExisting().parallel(1)).run();

        assert !report.cancelled();
        assert !report.isComplete();
        assert report.failed().size() == 1;
        assert report.failed().keySet().stream().map(Location::name).toList().equals(List.of("b"));
        assert report.failed().values().iterator().next() instanceof java.nio.file.FileAlreadyExistsException;
        assert report.retryable().size() == 1;
        assert report.transferred().size() == 2;
        assert report.toString().equals("TransferReport[2 transferred, 0 skipped, 1 failed]");
        assert out.file("In/a").text().trim().equals("new-a");
        assert out.file("In/b").text().trim().equals("old-b");
        assert out.file("In/c").text().trim().equals("new-c");
    }

    // =======================================================
    // Synchronization and timestamps
    // =======================================================
    @Test
    void syncInCopyModeDeletesStaleFilesButRespectsTheSelection() {
        Directory in = locateDirectory("In", $ -> {
            $.file("keep.txt", "new");
            $.file("keep.log", "new-log");
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("In", () -> {
                $.file("keep.txt", "old");
                $.file("stale.txt", "stale");
                $.file("stale.log", "stale-log");
            });
        });

        TransferReport report = Transfer.of(in).to(out).option(o -> o.sync().glob("**/*.txt")).run();

        assert report.isComplete() : String.valueOf(report.failed());
        assert out.file("In/keep.txt").text().trim().equals("new");
        assert out.file("In/stale.txt").isAbsent() : "a stale selected file is removed by sync";
        assert out.file("In/stale.log").isPresent() : "a file outside the selection is left alone";
        assert out.file("In/keep.log").isAbsent() : "a file outside the selection is not copied";
        assert in.file("keep.log").isPresent() : "a copy leaves the source alone";
    }

    @Test
    void copyPreservesFileAndDirectoryTimestamps() {
        Instant fileTime = Instant.parse("2020-05-06T07:08:09Z");
        Instant dirTime = Instant.parse("2020-01-02T03:04:05Z");
        Directory in = locateDirectory("In", $ -> {
            $.dir("sub", () -> {
                $.file("a", "alpha");
            });
        });
        in.file("sub/a").lastModifiedTime(fileTime);
        in.directory("sub").lastModifiedTime(dirTime);
        in.lastModifiedTime(dirTime);
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).parallel(1).run();

        assert report.isComplete();
        assert out.file("In/sub/a").lastModifiedTime().truncatedTo(ChronoUnit.MILLIS).equals(fileTime);
        assert out.directory("In/sub").lastModifiedTime().truncatedTo(ChronoUnit.MILLIS).equals(dirTime);
        assert out.directory("In").lastModifiedTime().truncatedTo(ChronoUnit.MILLIS).equals(dirTime);
    }

    @Test
    void movingWithKeepEmptyDirectoriesPreservesEmptyFoldersInDestination() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
            $.dir("empty", () -> {
                $.dir("nested");
            });
        });
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.of(in).to(out).move().keepEmptyDirectories()
                .option(o -> o.glob("**")).run();

        assert report.isComplete();
        assert out.file("In/1").isPresent();
        assert out.directory("In/empty/nested").isPresent();
        assert in.isAbsent() : "the source tree still moves away";
    }

    // =======================================================
    // Routes
    // =======================================================
    @Test
    void routesMixPlannedAndRelativeDestinations() {
        File first = locateFile("first", "one");
        File second = locateFile("second", "two");
        Directory out = locateDirectory("Out");

        TransferReport report = Transfer.routes(new Transfer.Route(first, out.file("renamed.txt")),
                new Transfer.Route(second, null)).to(out).parallel(1).run();

        assert report.isComplete() : String.valueOf(report.failed());
        assert report.transferred().size() == 2;
        assert out.file("renamed.txt").text().trim().equals("one");
        assert out.file("second").text().trim().equals("two");
        assert first.isPresent();
        assert second.isPresent();
    }

    @Test
    void movingATreeOntoAnExistingDirectoryFallsBackToFileTransfers() {
        Directory in = locateDirectory("In", $ -> {
            $.file("a", "alpha");
            $.file("b", "beta");
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("moved", () -> {
                $.file("old", "old");
            });
        });

        TransferReport report = Transfer.routes(new Transfer.Route(in, out.directory("moved"))).move().run();

        assert report.isComplete() : String.valueOf(report.failed());
        assert report.transferred().size() == 2 : "an occupied destination cannot take the single-rename path";
        assert out.file("moved/a").text().trim().equals("alpha");
        assert out.file("moved/b").text().trim().equals("beta");
        assert out.file("moved/old").text().trim().equals("old");
        assert in.isAbsent();
    }

    @Test
    void cancellingBetweenWholeTreeRenamesKeepsWhatAlreadyMoved() {
        Directory one = locateDirectory("One", $ -> {
            $.file("1", "one");
        });
        Directory two = locateDirectory("Two", $ -> {
            $.file("2", "two");
        });
        Directory out = locateDirectory("Out");
        Transfer transfer = Transfer.of(one, two).to(out).move().stopWhen(() -> out.directory("One").isPresent());

        TransferReport report = transfer.run();

        assert report.cancelled();
        assert report.transferred().size() == 1;
        assert report.transferred().get(0).name().equals("One");
        assert out.file("One/1").text().trim().equals("one");
        assert one.isAbsent();
        assert two.file("2").isPresent() : "the tree after the stop must be left behind";
        assert out.directory("Two").isAbsent();
    }

    @Test
    void stoppingWhilePlanningAMoveCancelsBeforeRenamingAnything() {
        Directory one = locateDirectory("One", $ -> {
            $.file("1", "one");
        });
        Directory two = locateDirectory("Two", $ -> {
            $.file("2", "two");
        });
        Directory out = locateDirectory("Out");
        AtomicInteger checks = new AtomicInteger();
        Transfer transfer = Transfer.of(one, two).to(out).move().stopWhen(() -> checks.incrementAndGet() >= 2);

        TransferReport report = transfer.run();

        assert report.cancelled();
        assert report.transferred().isEmpty();
        assert one.file("1").isPresent();
        assert two.file("2").isPresent();
        assert out.directory("One").isAbsent();
        assert out.directory("Two").isAbsent();
    }

    // =======================================================
    // Large, empty and zero-byte files
    // =======================================================
    @Test
    void replacingALargeExistingFileLeavesItWholeAndRemovesStaging(@TempDir Path directory) throws IOException {
        Path source = directory.resolve("source.bin");
        Path target = Files.writeString(directory.resolve("target.bin"), "original");
        byte[] payload = new byte[5 * 1024 * 1024];
        for (int index = 0; index < payload.length; index++) {
            payload[index] = (byte) (index * 31);
        }
        Files.write(source, payload);
        Transfer transfer = Transfer.routes(new Transfer.Route(Locator.file(source), Locator.file(target)));

        List<Mark> marks = marks(transfer);

        assert transfer.result().isComplete();
        assert Files.mismatch(source, target) == -1;
        assert Files.size(target) == payload.length;
        assert marks.get(marks.size() - 1).done() == payload.length;
        assertMonotonic(marks);
        try (var files = Files.list(directory)) {
            assert files.count() == 2 : "no staging file should remain";
        }
    }

    @Test
    void emptyFileIsCopiedAndFinishesTheProgress(@TempDir Path directory) throws IOException {
        Path source = Files.createFile(directory.resolve("empty.bin"));
        Path target = directory.resolve("copy.bin");

        TransferReport report = Transfer.routes(new Transfer.Route(Locator.file(source), Locator.file(target))).run();

        assert report.isComplete();
        assert Files.exists(target);
        assert Files.size(target) == 0;
        assert report.transferred().size() == 1;
        assert report.progress().totalFiles == 1;
        assert report.progress().totalSize == 0;
        assert report.progress().completedFiles() == 1;
        assert report.progress().completedSize() == 0;
        assert report.progress().rateByFiles() == 100;
        assert report.progress().rateBySize() == 100;
        assert report.progress().remainingSize() == 0;
    }

    // =======================================================
    // Units and unit snapshots
    // =======================================================
    @Test
    void unitPercentAndMovingStateFollowTheUnit() {
        File source = locateFile("unit.txt", "x");
        Path target = Path.of("target.txt");

        Transfer.Unit queued = new Transfer.Unit(source, target, 200, 50, Transfer.Unit.State.QUEUED);
        assert queued.percent() == 25;
        assert !queued.isMoving();
        assert queued.toString().equals("Unit[unit.txt, 50/200, QUEUED]");

        Transfer.Unit running = new Transfer.Unit(source, target, 200, 100, Transfer.Unit.State.RUNNING);
        assert running.percent() == 50;
        assert running.isMoving();

        Transfer.Unit overflow = new Transfer.Unit(source, target, 100, 300, Transfer.Unit.State.RUNNING);
        assert overflow.percent() == 100;

        for (Transfer.Unit.State state : Transfer.Unit.State.values()) {
            Transfer.Unit zero = new Transfer.Unit(source, target, 0, 0, state);
            int expected = state == Transfer.Unit.State.DONE || state == Transfer.Unit.State.SKIPPED
                    || state == Transfer.Unit.State.FAILED ? 100 : 0;
            assert zero.percent() == expected : state + " -> " + zero.percent();
        }
    }

    @Test
    void unitsAreEmptyBeforeMeasuringAndZeroLimitsReturnNoEntries() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 3; index++) {
                $.file("file" + index, "value " + index);
            }
        });
        Directory out = locateDirectory("Out");
        Transfer transfer = Transfer.of(in).to(out);

        assert transfer.units().isEmpty();
        Transfer.Units before = transfer.units(2);
        assert before.total() == 0;
        assert before.done() == 0;
        assert before.skipped() == 0;
        assert before.units().isEmpty();

        transfer.run();

        Transfer.Units zero = transfer.units(0);
        assert zero.total() == 3;
        assert zero.done() == 3;
        assert zero.skipped() == 0;
        assert zero.units().isEmpty();

        Transfer.Units negative = transfer.units(-1);
        assert negative.total() == 3;
        assert negative.done() == 3;
        assert negative.units().isEmpty();
    }

    @Test
    void unbufferedGateIgnoresSmallFilesOrDisabledThrottling() throws IOException {
        Path from = Path.of("small-source.bin");
        Path to = Path.of("small-target.bin");
        Transfer.UnbufferedGate gate = new Transfer.UnbufferedGate(true);

        assert gate.acquire(from, to, 1024, () -> false) == null : "a small file never takes the unbuffered slot";
        gate.release(null);
        assert new Transfer.UnbufferedGate(false).acquire(from, to, 1024, () -> false) == null;
    }
}
