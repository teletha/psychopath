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
import java.nio.ByteBuffer;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
}
