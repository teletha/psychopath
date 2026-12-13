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

/**
 * You can get detailed progress information on the process.
 */
public class Progress {

    /** Total number of files to be processed */
    public final int totalFiles;

    /** Number of files processed */
    private int completedFiles;

    /** Total data size (byte) to be processed */
    public final long totalSize;

    /** Processed data size (byte) */
    private long completedSize;

    /** Bytes already transferred for the files which are not completed yet. */
    private long inflightSize;

    /** Files taken up and not settled yet. */
    private int inflightCount;

    /** The starting time. (nano) */
    public final long startingTime = System.nanoTime();

    /** The current processing file. */
    public Location location;

    private long size = -1;

    /**
     * @param totalFiles
     * @param totalSize
     */
    Progress(int totalFiles, long totalSize) {
        this.totalFiles = totalFiles;
        this.totalSize = totalSize;
    }

    /**
     * Update progress.
     * 
     * @param file
     * @return
     */
    Progress update(Location file) {
        location = file;
        long current = Math.max(0, location.size());

        // Count the file being reported as processed: the final event then reaches totalFiles and
        // totalSize instead of stopping one file short of completion.
        completedFiles++;
        completedSize += current;
        size = current;

        return this;
    }

    /**
     * <p>
     * Update progress with an already measured size.
     * </p>
     * <p>
     * A moving file is gone by the time it is reported, so the transfer engine measures the tree
     * upfront and supplies the number instead of re-reading the (deleted) source.
     * </p>
     *
     * @param file A processed {@link Location}.
     * @param size A transferred data size of the file. (byte)
     * @return
     */
    Progress update(Location file, long size) {
        location = file;
        long current = Math.max(0, size);
        completedFiles++;
        completedSize += current;
        // The partial bytes counted for this file become part of the completed total.
        inflightSize = Math.max(0, inflightSize - current);
        this.size = current;

        return this;
    }

    /**
     * Set the amount of bytes transferred for the files which are still in progress. It keeps the
     * reported progress monotonic without counting a file twice when it finishes.
     *
     * @param bytes A total of partial transfers. (byte)
     * @return
     */
    Progress inflight(long bytes) {
        inflightSize = Math.max(0, bytes);

        return this;
    }

    /**
     * Calculate the number of completed files.
     * 
     * @return
     */
    public int completedFiles() {
        return completedFiles;
    }

    /**
     * Set the number of files which have been taken up and not settled yet, so a bar which is clearly
     * moving can say what is in it even before the first file finishes.
     *
     * @param files A number of files in progress.
     * @return
     */
    Progress inflightFiles(int files) {
        inflightCount = Math.max(0, files);

        return this;
    }

    /**
     * Calculate the data size (byte) of completed files, including the bytes already transferred
     * for the files still in progress.
     * 
     * @return
     */
    public long completedSize() {
        return completedSize + inflightSize;
    }

    /**
     * Calculate the number of files which are being processed at the moment.
     * <p>
     * These are files counted neither as completed nor as remaining: a transfer of three large files
     * shows {@code 3} here while {@code completedFiles()} is still {@code 0}.
     * </p>
     *
     * @return
     */
    public int inflightFiles() {
        return inflightCount;
    }

    /**
     * Calculate the number of remaining files.
     * 
     * @return
     */
    public int remainingFiles() {
        return totalFiles - completedFiles;
    }

    /**
     * Calculate the data size (byte) of remaining files.
     * 
     * @return
     */
    public long remainingSize() {
        return Math.max(0, totalSize - completedSize());
    }

    /**
     * Calculate the progress rate by number of files. (0 ~ 100)
     * 
     * @return
     */
    public int rateByFiles() {
        return totalFiles == 0 ? 100 : Math.round(completedFiles * 100 / totalFiles);
    }

    /**
     * Calculate the progress rate by data size. (0 ~ 100)
     * 
     * @return
     */
    public int rateBySize() {
        // The division stays whole, so a rate is a step rather than a flicker.
        return totalSize == 0 ? 100 : (int) Math.min(100, completedSize() * 100 / totalSize);
    }

    /**
     * Estimate the elapsed time of the current processing.
     * 
     * @return
     */
    public long elapsedTime() {
        return System.nanoTime() - startingTime;
    }

    /**
     * Estimate the remaining time of the current processing.
     * 
     * @return
     */
    public long remainingTime() {
        long done = completedSize();

        return done == 0 ? 0 : elapsedTime() * remainingSize() / done;
    }
}