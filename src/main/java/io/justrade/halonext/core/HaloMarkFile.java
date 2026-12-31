/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import java.io.File;
import java.nio.file.Path;
import org.agrona.MarkFile;
import org.agrona.concurrent.EpochClock;

/**
 * Liveness mark file that prevents two engines from opening the same database
 * directory concurrently (the single-writer invariant). Modelled on the Aeron
 * Archive mark file: a small memory-mapped file holding a version and a heartbeat
 * timestamp that the owning engine refreshes periodically. On open, if an existing
 * mark file is still being refreshed within the activity timeout, the open is
 * rejected; a stale (crashed or cleanly closed) mark file is reclaimed.
 *
 * <p>The file lives in a dedicated {@code mark/} subdirectory because the backing
 * {@link MarkFile} reclaims a stale instance by deleting and recreating its parent
 * directory; it must never be pointed at the database directory itself.
 */
public final class HaloMarkFile implements AutoCloseable {

    static final String MARK_DIR = "mark";
    static final String FILENAME = "halo.mark";

    static final int VERSION_FIELD_OFFSET = 0;
    static final int TIMESTAMP_FIELD_OFFSET = 8;
    static final int HEADER_LENGTH = 4096;

    /** halo-next mark file layout version. */
    static final int VERSION = 1;

    /** Timestamp written on clean close so a subsequent open sees the file as stale. */
    private static final long CLEAN_CLOSE_TIMESTAMP = 0L;

    private final MarkFile markFile;
    private final EpochClock clock;

    /**
     * Opens (or reclaims) the mark file for {@code databaseDir}. Throws
     * {@link IllegalStateException} if another engine is actively refreshing it.
     *
     * @param databaseDir the database directory; the mark file is created under its {@code mark/} subdirectory.
     * @param timeoutMs the activity timeout; a heartbeat older than this marks the file stale.
     * @param clock epoch clock used for heartbeat timestamps.
     */
    public HaloMarkFile(final Path databaseDir, final long timeoutMs, final EpochClock clock) {
        this.clock = clock;
        final File markDir = databaseDir.resolve(MARK_DIR).toFile();
        this.markFile = new MarkFile(
                markDir,
                FILENAME,
                false,
                false,
                VERSION_FIELD_OFFSET,
                TIMESTAMP_FIELD_OFFSET,
                HEADER_LENGTH,
                timeoutMs,
                clock,
                HaloMarkFile::checkVersion,
                null);
        markFile.timestampRelease(clock.time());
        markFile.signalReady(VERSION);
    }

    /** Refreshes the heartbeat timestamp as proof of life. Called from the heartbeat loop. */
    public void updateHeartbeat() {
        markFile.timestampRelease(clock.time());
    }

    @Override
    public void close() {
        if (!markFile.isClosed()) {
            markFile.timestampRelease(CLEAN_CLOSE_TIMESTAMP);
            markFile.close();
        }
    }

    private static void checkVersion(final int version) {
        if (version != 0 && version != VERSION) {
            throw new IllegalStateException("incompatible mark file version: " + version + ", expected: " + VERSION);
        }
    }
}
