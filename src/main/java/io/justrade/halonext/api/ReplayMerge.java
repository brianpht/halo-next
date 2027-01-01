/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.api;

import java.nio.file.Path;
import org.agrona.CloseHelper;
import org.agrona.ErrorHandler;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.SleepingMillisIdleStrategy;

/**
 * Background replay-merge follower: it catches a replica up to a source and then keeps
 * following the source's live stream, the halo-next analogue of Aeron Archive's
 * replay-merge. A dedicated Agrona {@link Agent} loop repeatedly measures the source
 * head, and whenever the replica is behind it pulls and applies the incremental change
 * delta through a {@link Follower}, durably advancing the persisted cursor.
 *
 * <p>The loop is rate-limited by a {@link SleepingMillisIdleStrategy}: when the replica
 * is caught up it sleeps for the configured interval rather than spinning, bounding the
 * IO it imposes on the source and follower. Following is asynchronous and eventually
 * consistent: under steady writes the replica stays within a bounded lag, and once
 * writes stop it converges to the source's live state. Delivery is idempotent and the
 * cursor is crash-safe (see {@link Follower}), so the loop can stop and resume freely.
 *
 * <p>This follower does not own the source or target databases; the caller opens and
 * closes them. Close the {@code ReplayMerge} before closing either database so the loop
 * stops touching them. The lag accessors are eventually-consistent monitoring snapshots.
 */
public final class ReplayMerge implements AutoCloseable {

    /** Default idle sleep between polls when the replica is caught up. */
    public static final long DEFAULT_IDLE_INTERVAL_MS = 10;

    private final ChangeSource source;
    private final Follower follower;
    private final AgentRunner runner;

    private volatile long sourceHead;
    private volatile long followerCursor;
    private volatile Throwable error;
    private boolean started;

    /**
     * Creates a replay-merge follower with the default idle interval.
     *
     * @param source the source database to follow.
     * @param target the replica to apply changes to.
     * @param cursorFile the durable cursor file tracking the replica's progress.
     * @throws HaloDBException if the cursor file cannot be read.
     */
    public ReplayMerge(final ChangeSource source, final HaloDB target, final Path cursorFile) throws HaloDBException {
        this(source, target, cursorFile, DEFAULT_IDLE_INTERVAL_MS);
    }

    /**
     * Creates a replay-merge follower.
     *
     * @param source the source database to follow.
     * @param target the replica to apply changes to.
     * @param cursorFile the durable cursor file tracking the replica's progress.
     * @param idleIntervalMs idle sleep in milliseconds between polls when caught up
     *     (the loop rate limit); must be positive.
     * @throws HaloDBException if the cursor file cannot be read.
     */
    public ReplayMerge(final ChangeSource source, final HaloDB target, final Path cursorFile, final long idleIntervalMs)
            throws HaloDBException {
        if (idleIntervalMs <= 0) {
            throw new IllegalArgumentException("idleIntervalMs must be positive, was " + idleIntervalMs);
        }
        this.source = source;
        this.follower = new Follower(target, cursorFile);
        this.followerCursor = follower.cursor();
        final ErrorHandler errorHandler = throwable -> this.error = throwable;
        this.runner = new AgentRunner(new SleepingMillisIdleStrategy(idleIntervalMs), errorHandler, null, new Loop());
    }

    /** Starts the background follower loop. Idempotent. */
    public synchronized void start() {
        if (!started) {
            started = true;
            AgentRunner.startOnThread(runner);
        }
    }

    /** The last source head sequence observed by the loop (monitoring snapshot). */
    public long sourceHead() {
        return sourceHead;
    }

    /** The last applied cursor (monitoring snapshot); equals the persisted follower cursor. */
    public long cursor() {
        return followerCursor;
    }

    /** Current lag: source head minus applied cursor, never negative (monitoring snapshot). */
    public long lag() {
        return Math.max(0, sourceHead - followerCursor);
    }

    /** True when the last observed cursor has reached the last observed source head. */
    public boolean isCaughtUp() {
        return followerCursor >= sourceHead;
    }

    /** The most recent error thrown by the loop, or {@code null} if none. */
    public Throwable error() {
        return error;
    }

    @Override
    public void close() {
        CloseHelper.quietClose(runner);
    }

    private final class Loop implements Agent {

        @Override
        public int doWork() throws Exception {
            final long head = source.headSequenceNumber();
            sourceHead = head;
            if (followerCursor < head) {
                followerCursor = follower.apply(source);
                return 1;
            }
            return 0;
        }

        @Override
        public String roleName() {
            return "halo-replay-merge";
        }
    }
}
