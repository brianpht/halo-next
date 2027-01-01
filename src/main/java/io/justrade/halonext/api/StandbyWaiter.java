/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.api;

import io.justrade.halonext.config.HaloDBOptions;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Opens a database directory as soon as it becomes available, for shared-storage failover
 * (ADR-0015, Case 1). A standby points at the same directory as the primary; the liveness
 * mark file (ADR-0007) lets only one engine hold it as the active writer, so the standby's
 * open is rejected with {@link IllegalStateException} while the primary is alive. This
 * helper retries until the primary releases the directory (a clean close, or a crash whose
 * mark file goes stale after the activity timeout), then opens and returns the engine -
 * giving true, coordinator-free fencing (the mark file guarantees no two active writers).
 */
public final class StandbyWaiter {

    private StandbyWaiter() {}

    /**
     * Retries {@link HaloDB#open(Path, HaloDBOptions)} until the directory is acquired or
     * {@code timeoutMs} elapses, sleeping {@code retryIntervalMs} between attempts.
     *
     * @param directory the shared database directory.
     * @param options the engine options (the mark file must be enabled).
     * @param retryIntervalMs sleep between acquire attempts, in milliseconds.
     * @param timeoutMs overall wait budget, in milliseconds.
     * @return the opened database.
     * @throws HaloDBException if the wait times out or open fails for another reason.
     * @throws InterruptedException if the waiting thread is interrupted.
     */
    public static HaloDB openWhenAvailable(
            final Path directory, final HaloDBOptions options, final long retryIntervalMs, final long timeoutMs)
            throws HaloDBException, InterruptedException {
        final long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            try {
                return HaloDB.open(directory, options);
            } catch (final IllegalStateException activeMarkFile) {
                if (System.currentTimeMillis() >= deadline) {
                    throw new HaloDBException(
                            "timed out waiting to acquire database directory " + directory, activeMarkFile);
                }
                Thread.sleep(retryIntervalMs);
            }
        }
    }

    /** Convenience overload taking the directory as a string path. */
    public static HaloDB openWhenAvailable(
            final String directory, final HaloDBOptions options, final long retryIntervalMs, final long timeoutMs)
            throws HaloDBException, InterruptedException {
        return openWhenAvailable(Paths.get(directory), options, retryIntervalMs, timeoutMs);
    }
}
