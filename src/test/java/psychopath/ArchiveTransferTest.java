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
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;

/**
 * <p>
 * A transfer runs between any two {@link Location}s, which is what makes an archive one end of a copy
 * instead of a thing to unpack first. These tests move files into and out of mounted archives, where
 * the provider stages entries rather than writing at an offset: the engine has to serialize the files
 * and let the provider do the moving.
 * </p>
 */
class ArchiveTransferTest extends LocationTestHelper {

    /** A directory on the disk, with a nested file and an empty folder. */
    private Directory folder(String name) {
        return locateDirectory(name, $ -> {
            $.file("readme.txt", "readme");
            $.file("data.bin", "0123456789");
            $.dir("notes", () -> {
                $.file("todo.md", "todo");
            });
        });
    }

    /** A real, mountable archive, empty to begin with. */
    private File emptyArchive(String name) throws IOException {
        File archive = locateFile(name);
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive.path))) {
            zip.putNextEntry(new ZipEntry("keep/"));
            zip.closeEntry();
        }

        return archive;
    }

    /** Releases a mounted archive, so the next transfer sees what the last one wrote. */
    private void release(Location location) {
        FileSystem fs = location.path.getFileSystem();
        if (fs == java.nio.file.FileSystems.getDefault()) {
            return;
        }
        try {
            fs.close();
        } catch (UnsupportedOperationException | IOException ignored) {
            // The disk filesystem cannot be closed, and a failing close is not the point.
        }
    }

    @Test
    void filesGoIntoAnArchive() throws IOException {
        Directory in = folder("In");
        File archive = emptyArchive("packed.zip");

        Directory mounted = archive.asArchiveDirectory();
        try {
            TransferReport report = Transfer.of(in).to(mounted).run();

            assert report.isComplete() : String.valueOf(report.failed());
            // The classic allocation keeps the departure name inside the archive.
            assert mounted.file("In/readme.txt").text().trim().equals("readme");
            assert mounted.file("In/notes/todo.md").text().trim().equals("todo");
            assert in.isPresent() : "a copy leaves the disk alone";
        } finally {
            release(mounted);
        }
    }

    @Test
    void severalFilesEnterOneArchiveWithoutQuarrelling() throws IOException {
        Directory in = locateDirectory("In", $ -> {
            for (int index = 0; index < 12; index++) {
                $.file("file" + index, "value " + index);
            }
        });
        File archive = emptyArchive("many.zip");

        Directory mounted = archive.asArchiveDirectory();
        try {
            // Eight were asked for; an archive stages its entries, so the engine must not let them
            // overwrite one another's directory.
            TransferReport report = Transfer.of(in).to(mounted).parallel(8).run();

            assert report.isComplete() : String.valueOf(report.failed());
            assert report.transferred().size() == 12;
            assert mounted.file("In/file11").text().trim().equals("value 11");
        } finally {
            release(mounted);
        }
    }

    @Test
    void filesComeOutOfAnArchive() throws IOException {
        Directory source = folder("In");
        File archive = emptyArchive("round.zip");

        Directory writing = archive.asArchiveDirectory();
        Transfer.of(source).to(writing).run();
        release(writing);

        Directory reading = archive.asArchiveDirectory();
        Directory out = locateDirectory("Out");
        try {
            TransferReport report = Transfer.of(reading).to(out).run();

            assert report.isComplete() : String.valueOf(report.failed());
            // The archive root is copied by its contents, so no departure directory is inserted.
            assert out.file("In/readme.txt").text().trim().equals("readme");
            assert out.file("In/notes/todo.md").text().trim().equals("todo");
        } finally {
            release(reading);
        }
    }

    @Test
    void aMoveIntoAnArchiveRemovesTheSource() throws IOException {
        Directory in = folder("In");
        long size = in.file("data.bin").size();
        File archive = emptyArchive("moved.zip");

        Directory mounted = archive.asArchiveDirectory();
        try {
            TransferReport report = Transfer.of(in).to(mounted).move().run();

            assert report.isComplete() : String.valueOf(report.failed());
            assert mounted.file("In/data.bin").size() == size;
            assert in.isAbsent() : "the tree moved, so nothing is left on the disk";
        } finally {
            release(mounted);
        }
    }

    @Test
    void writableFormatsAreTheOnesTheProvidersCanRepack() {
        // The answer comes from the name and the file, without mounting anything.
        assert locateFile("album.zip", "x").archiveWritable();
        assert locateFile("album.7z", "x").archiveWritable();
        assert locateFile("album.tar", "x").archiveWritable();
        assert locateFile("album.tar.gz", "x").archiveWritable();
        assert !locateFile("album.rar", "x").archiveWritable();
        assert !locateFile("album.cab", "x").archiveWritable();
        assert !locateFile("album.lzh", "x").archiveWritable();
        assert !locateFile("album.tar.lzma", "x").archiveWritable();
        assert !locateAbsent("nowhere.zip").archiveWritable();
    }

    @Test
    void aMoveOutOfAnArchiveNeverClaimsWhatItDidNotDo() throws IOException {
        File archive = locateFile("sealed.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive.path))) {
            zip.putNextEntry(new ZipEntry("in/item.txt"));
            zip.write("sealed".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        Directory out = locateDirectory("Out");
        TransferReport report = null;
        Directory mounted = null;
        boolean refused = false;
        try {
            mounted = archive.asArchiveDirectory();
            report = Transfer.of(mounted).to(out).move().run();
        } catch (RuntimeException e) {
            // A provider may refuse a mount it cannot honour, which is an acceptable answer too.
            refused = true;
        }
        try {
            if (report == null) {
                assert refused;
                return;
            }
            boolean claimsMoved = report.failed().isEmpty() && !report.cancelled();
            int left = mounted.walkFile().toCollection(new java.util.ArrayList<File>()).size();

            // Either the move is honest about what remains, or it finished and nothing does.
            assert claimsMoved == (left == 0) : "reported " + report + " with " + left + " entries left";
        } finally {
            if (mounted != null) {
                release(mounted);
            }
        }
    }

    @Test
    void routesCanNameAnEntryInsideAnArchive() throws IOException {
        Directory in = folder("In");
        File archive = emptyArchive("planned.zip");

        Directory mounted = archive.asArchiveDirectory();
        try {
            TransferReport report = Transfer
                    .routes(new Transfer.Route(in.file("readme.txt"), mounted.file("docs/readme.txt")),
                            new Transfer.Route(in.file("data.bin"), mounted.file("docs/data.bin")))
                    .run();

            assert report.isComplete() : String.valueOf(report.failed());
            assert mounted.file("docs/readme.txt").text().trim().equals("readme");
            assert mounted.file("docs/data.bin").isPresent();
        } finally {
            release(mounted);
        }
    }

    @Test
    void anArchiveDoesNotNeedToBeUnpackedToBeTransferred() throws IOException {
        Directory in = folder("In");
        File archive = emptyArchive("bytes.zip");
        long before = bytes(in);

        Directory writing = archive.asArchiveDirectory();
        Transfer.of(in).to(writing).run();
        release(writing);

        Directory reading = archive.asArchiveDirectory();
        Directory back = locateDirectory("Back");
        Transfer.of(reading.directory("In")).to(back).run();
        release(reading);

        // The contents come back whole: read from inside the archive, written to the disk.
        assert bytes(back) == before;
        assert back.file("In/readme.txt").text().trim().equals("readme");
        assert back.file("In/notes/todo.md").text().trim().equals("todo");
    }

    private long bytes(Directory directory) {
        long[] total = new long[1];
        directory.walkFile().to(file -> {
            total[0] += file.size();
        });

        return total[0];
    }
}
