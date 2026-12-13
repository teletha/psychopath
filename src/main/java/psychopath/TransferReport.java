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

import java.util.List;
import java.util.Map;

/**
 * <p>
 * What a {@link Transfer} actually did. A transfer which was cancelled or hit a read-only share is a
 * normal ending rather than an exception, so the caller can decide whether to retry the missing
 * pieces:
 * </p>
 *
 * <pre>
 * {@code
 * TransferReport report = Transfer.of(source).to(destination).parallel(8).run();
 * report.failed().forEach((file, cause) -> log.warn(file + " : " + cause));
 * }
 * </pre>
 *
 * @param progress The final state of the {@link Progress}.
 * @param transferred The sources which reached the destination.
 * @param skipped The sources left alone because the destination already had them.
 * @param failed The sources which could not be transferred, and why.
 * @param cancelled {@code true} if the transfer was stopped before it finished.
 */
public record TransferReport(Progress progress, List<Location> transferred, List<Location> skipped,
        Map<Location, Throwable> failed, boolean cancelled) {

    /**
     * @return {@code true} if everything asked for arrived and nothing failed.
     */
    public boolean isComplete() {
        return !cancelled && failed.isEmpty();
    }

    /**
     * The sources which still need to be sent, i.e. the ones which failed.
     *
     * @return
     */
    public List<Location> retryable() {
        return List.copyOf(failed.keySet());
    }

    /**
     * @return A description of the outcome, for logs and error dialogs.
     */
    @Override
    public String toString() {
        return "TransferReport[" + transferred.size() + " transferred, " + skipped.size() + " skipped, "
                + failed.size() + " failed" + (cancelled ? ", cancelled" : "") + "]";
    }
}
