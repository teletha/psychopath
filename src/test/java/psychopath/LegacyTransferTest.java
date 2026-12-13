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

import java.nio.file.FileAlreadyExistsException;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * <p>
 * The classic copy and move streams, now carried by {@link Transfer}. These tests hold the contract
 * callers have always relied on: one announcement per selected file, a file which was looked at but
 * left alone is still announced, totals which match, and a failure which ends the operation.
 * </p>
 * <p>
 * What is deliberately not asserted is the order files arrive in when several travel at once, which is
 * the price of the speed. {@code parallel(1)} buys it back.
 * </p>
 */
class LegacyTransferTest extends LocationTestHelper {

    private Directory tree(String name) {
        return locateDirectory(name, $ -> {
            for (int index = 0; index < 12; index++) {
                $.file("file" + index, "value " + index);
            }
            $.dir("deep", () -> {
                $.file("nested", "nested value");
            });
        });
    }

    @Test
    void observeAnnouncesEverySelectedFile() {
        Directory in = tree("In");
        Directory out = locateDirectory("Out");

        List<Location> announced = in.observeCopyingTo(out, o -> o).toList();

        assert announced.size() == 13;
        assert out.walkFile().toCollection(new ArrayList<File>()).size() == 13;
    }

    @Test
    void aSkippedFileIsStillAnnounced() {
        Directory in = tree("In");
        Directory out = locateDirectory("Out", $ -> {
            $.dir("In", () -> {
                $.file("file0", "kept");
            });
        });

        List<Location> announced = in.observeCopyingTo(out, o -> o.skipExisting()).toList();

        // The classic stream announces a file and then declines to overwrite it, so the count holds
        // while the destination keeps its own content.
        assert announced.size() == 13;
        assert out.file("In/file0").text().trim().equals("kept");
        assert out.file("In/file1").isPresent();
    }

    @Test
    void trackCountsFilesAndBytesAsItGoes() {
        Directory in = tree("In");
        Directory out = locateDirectory("Out");
        long[] total = new long[1];
        in.walkFile().to(file -> total[0] += file.size());
        List<int[]> seen = new ArrayList();

        in.trackCopyingTo(out, o -> o).to(progress -> {
            seen.add(new int[] {progress.completedFiles()});
        });

        assert seen.size() == 13;
        for (int index = 0; index < seen.size(); index++) {
            assert seen.get(index)[0] == index + 1 : "one event per file, counting up : " + seen;
        }

        Progress[] last = new Progress[1];
        in.trackMovingTo(locateDirectory("Moved"), o -> o).to(progress -> last[0] = progress);
        assert last[0].completedFiles() == 13;
        assert last[0].completedSize() == total[0];
        assert last[0].totalFiles == 13;
        assert last[0].totalSize == total[0];
    }

    @Test
    void aFailureEndsTheStream() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
            $.file("2", "two");
        });
        Directory out = locateDirectory("Out", $ -> {
            $.dir("In", () -> {
                $.file("1", "already there");
            });
        });

        Throwable[] failure = new Throwable[1];
        in.observeCopyingTo(out, o -> o.stopExisting()).to(location -> {
        }, error -> failure[0] = error);

        assert failure[0] != null : "the classic stream reports a failure rather than swallowing it";
        assert failure[0] instanceof FileAlreadyExistsException : String.valueOf(failure[0]);
    }

    @Test
    void parallelOneKeepsTheTreeOrder() {
        Directory in = tree("In");
        Directory out = locateDirectory("Out");

        List<String> names = in.observeCopyingTo(out, o -> o.parallel(1)).map(Location::name).toList();

        assert names.equals(in.walkFile().map(Location::name).toList()) : names;
    }

    @Test
    void moveCarriesTheTreeAndEmptiesTheSource() {
        Directory in = tree("In");
        Directory out = locateDirectory("Out");

        in.trackMovingTo(out, o -> o).to(progress -> { });

        assert out.file("In/deep/nested").isPresent();
        assert in.isAbsent();
    }

    @Test
    void strippedMoveLeavesTheDepartureDirectoryBehind() {
        Directory in = locateDirectory("In", $ -> {
            $.file("1", "one");
            $.dir("gap");
        });
        Directory out = locateDirectory("Out");

        in.trackMovingTo(out, o -> o.strip()).to(progress -> { });

        assert out.file("1").isPresent();
        // Stripping asks for the contents, so the emptied shell is the caller's to keep.
        assert in.isDirectory();
    }

    /** A transfer of one file at a time should not need a thread of its own to do it. */
    @Test
    void oneWorkerMeansTheCallingThread() {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 8; index++) {
                $.file("file" + index, "value " + index);
            }
        });
        Directory out = locateDirectory("Out");
        String caller = Thread.currentThread().getName();
        List<String> threads = new ArrayList();

        Transfer.of(in).to(out).parallel(1).adaptive(false).progress()
                .to(progress -> {
                    threads.add(Thread.currentThread().getName());
                });

        assert !threads.isEmpty();
        assert threads.stream().allMatch(caller::equals) : "no pool was needed : " + threads;
        assert out.walkFile().toCollection(new ArrayList<File>()).size() == 8;
    }

    @Test
    void copyAndMoveReachTheSameResultAsEachOther() {
        Directory copied = tree("In");
        Directory moved = tree("Moved");
        Directory out = locateDirectory("Out");

        copied.trackCopyingTo(out.directory("here"), o -> o).to(progress -> { });
        moved.trackMovingTo(out.directory("there"), o -> o).to(progress -> { });

        assert match(out.directory("there"), $ -> {
            $.dir("Moved", () -> {
                for (int index = 0; index < 12; index++) {
                    $.file("file" + index, "value " + index);
                }
                $.dir("deep", () -> {
                    $.file("nested", "nested value");
                });
            });
        });
        assert out.directory("there").walkFile().toCollection(new ArrayList<File>()).size() == 13;
        assert moved.isAbsent();
        assert copied.isPresent();
    }
}
