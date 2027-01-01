/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.api;

import io.justrade.halonext.config.HaloDBOptions;
import io.justrade.halonext.core.ChangeConsumer;
import io.justrade.halonext.core.FileDescriptorConsumer;
import io.justrade.halonext.core.HaloEngine;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Public facade for the halo-next embedded key-value store: a fast, persistent,
 * append-only engine with an off-heap index and background compaction.
 */
public final class HaloDB implements AutoCloseable, ChangeSource {

    private final HaloEngine engine;

    private HaloDB(final HaloEngine engine) {
        this.engine = engine;
    }

    public static HaloDB open(final String directory, final HaloDBOptions options) throws HaloDBException {
        return open(Paths.get(directory), options);
    }

    public static HaloDB open(final File directory, final HaloDBOptions options) throws HaloDBException {
        return open(directory.toPath(), options);
    }

    public static HaloDB open(final Path directory, final HaloDBOptions options) throws HaloDBException {
        try {
            return new HaloDB(HaloEngine.open(directory, options));
        } catch (final IOException ex) {
            throw new HaloDBException("Failed to open database at " + directory, ex);
        }
    }

    public byte[] get(final byte[] key) throws HaloDBException {
        try {
            return engine.get(key);
        } catch (final IOException ex) {
            throw new HaloDBException(ex);
        }
    }

    public boolean put(final byte[] key, final byte[] value) throws HaloDBException {
        try {
            return engine.put(key, value);
        } catch (final IOException ex) {
            throw new HaloDBException(ex);
        }
    }

    public void delete(final byte[] key) throws HaloDBException {
        try {
            engine.delete(key);
        } catch (final IOException ex) {
            throw new HaloDBException(ex);
        }
    }

    public long size() {
        return engine.size();
    }

    /**
     * Returns the engine head sequence number: the latest sequence number assigned to a
     * mutation, or {@code 0} on a fresh engine. Useful for measuring replication lag
     * (source head minus a follower's applied cursor).
     */
    public long headSequenceNumber() {
        return engine.headSequenceNumber();
    }

    /** Returns the replication epoch (generation) from META; 0 unless a promotion bumped it (ADR-0015). */
    public long epoch() {
        return engine.epoch();
    }

    /**
     * Promotes this database to a new primary generation: bumps and durably persists the
     * replication epoch (ADR-0015). A node that later observes a higher epoch steps down,
     * preventing persistent split-brain after a failover. Returns the new epoch.
     */
    public long promote() throws HaloDBException {
        try {
            return engine.promote();
        } catch (final IOException ex) {
            throw new HaloDBException(ex);
        }
    }

    /**
     * Promotes this database only after {@code arbiter} grants leadership (ADR-0015). Use an
     * external-lease arbiter to also prevent transient dual-writes during a partition; with
     * the default {@link Arbiter#ALWAYS} this is equivalent to {@link #promote()}.
     *
     * @throws HaloDBException if the arbiter denies leadership or the epoch cannot be persisted.
     */
    public long promote(final Arbiter arbiter) throws HaloDBException {
        if (!arbiter.acquireLeadership()) {
            throw new HaloDBException("promotion denied: arbiter did not grant leadership");
        }
        return promote();
    }

    public HaloDBKeyIterator newKeyIterator() {
        return new HaloDBKeyIterator(engine);
    }

    public HaloDBIterator newIterator() {
        return new HaloDBIterator(engine);
    }

    public HaloDBStats stats() throws HaloDBException {
        try {
            return new HaloDBStats(
                    engine.size(),
                    engine.numberOfDataFiles(),
                    engine.numberOfTombstoneFiles(),
                    engine.totalStaleBytes(),
                    engine.numberOfPuts(),
                    engine.numberOfGets(),
                    engine.numberOfDeletes());
        } catch (final IOException ex) {
            throw new HaloDBException(ex);
        }
    }

    public void resetStats() {
        engine.resetStats();
    }

    /**
     * Visits each data file's catalog descriptor (file id, total bytes, stale bytes)
     * with current live values. Useful for inspecting compaction pressure per file.
     */
    /**
     * Streams a change delta (puts and deletes with source sequence at or after
     * {@code fromSequence}) to {@code consumer} for replication, incremental backup,
     * or change-data-capture. Returns the engine head sequence at the start of the
     * call; pass {@code head + 1} to resume. Use {@code fromSequence <= 1} for a full
     * transfer.
     */
    public long replayFrom(final long fromSequence, final ChangeConsumer consumer) throws HaloDBException {
        try {
            return engine.replayFrom(fromSequence, consumer);
        } catch (final IOException ex) {
            throw new HaloDBException(ex);
        }
    }

    /**
     * Convenience one-shot replication from this (source) database to {@code target}:
     * reads the last applied cursor from {@code cursorFile}, pulls the delta after it,
     * applies it to the target, and atomically persists the new cursor. Equivalent to
     * {@code new Follower(target, cursorFile).apply(this)}. Idempotent and resumable:
     * call it repeatedly (for example on a schedule) to keep the target caught up.
     *
     * @param target the replica to apply changes to.
     * @param cursorFile the durable cursor file tracking progress for this replica.
     * @return the source head sequence after applying (the new cursor).
     * @throws HaloDBException if the pull, apply, or cursor persist fails.
     */
    public long replicateTo(final HaloDB target, final Path cursorFile) throws HaloDBException {
        return new Follower(target, cursorFile).apply(this);
    }

    public void forEachFileDescriptor(final FileDescriptorConsumer visitor) {
        engine.forEachFileDescriptor(visitor);
    }

    public void pauseCompaction() {
        engine.pauseCompaction();
    }

    public void resumeCompaction() {
        engine.resumeCompaction();
    }

    public boolean isCompactionComplete() {
        return engine.isCompactionComplete();
    }

    public boolean snapshot() throws HaloDBException {
        try {
            return engine.snapshot();
        } catch (final IOException ex) {
            throw new HaloDBException(ex);
        }
    }

    public boolean clearSnapshot() throws HaloDBException {
        try {
            return engine.clearSnapshot();
        } catch (final IOException ex) {
            throw new HaloDBException(ex);
        }
    }

    public File getSnapshotDirectory() {
        return engine.getSnapshotDirectory().toFile();
    }

    @Override
    public void close() throws HaloDBException {
        try {
            engine.close();
        } catch (final IOException ex) {
            throw new HaloDBException(ex);
        }
    }
}
