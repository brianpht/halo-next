/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.api;

import io.justrade.halonext.core.ChangeConsumer;
import java.io.IOException;
import java.nio.file.Path;

/**
 * A crash-safe, resumable replication follower. It wraps a target (replica)
 * {@link HaloDB}, pulls a change delta from a source {@link HaloDB} with
 * {@link HaloDB#replayFrom}, applies it to the target, and durably persists the
 * last applied source cursor in a small CRC-checked {@link CursorFile} next to the
 * replica.
 *
 * <p>Crash safety comes from ordering: the delta is applied first, then the cursor
 * is persisted. If the follower dies after applying but before the cursor is
 * written, it resumes from the previous cursor and re-applies the overlapping
 * range; because {@code put} and {@code delete} delivery is idempotent, the replica
 * still converges without divergence. Consistency is eventual: a key changed after
 * an {@link #apply} is delivered on a later call.
 *
 * <p>The follower does not own the target database; the caller opens and closes it.
 * A {@code Follower} is not thread-safe; drive it from a single thread.
 */
public final class Follower {

    private final ChangeConsumer applier;
    private final Path cursorFile;
    private long cursor;

    /**
     * Creates a follower for {@code target}, loading the last applied cursor from
     * {@code cursorFile} (treated as {@code 0}, a full transfer, if missing or
     * corrupt).
     *
     * @param target the replica to apply changes to.
     * @param cursorFile the path of the durable cursor file (created on first apply).
     * @throws HaloDBException if the cursor file cannot be read.
     */
    public Follower(final HaloDB target, final Path cursorFile) throws HaloDBException {
        this.applier = new ApplyConsumer(target);
        this.cursorFile = cursorFile;
        try {
            this.cursor = CursorFile.read(cursorFile);
        } catch (final IOException ex) {
            throw new HaloDBException("Failed to read cursor file " + cursorFile, ex);
        }
    }

    /** The last source sequence number applied and persisted (0 before any apply). */
    public long cursor() {
        return cursor;
    }

    /**
     * Pulls the delta after the current cursor from {@code source}, applies it to the
     * target, and durably advances the cursor. Safe to call repeatedly to catch up.
     *
     * @param source the source database to replicate from.
     * @return the source head sequence after applying (the new cursor).
     * @throws HaloDBException if the pull, apply, or cursor persist fails.
     */
    public long apply(final ChangeSource source) throws HaloDBException {
        final long head = source.replayFrom(cursor + 1, applier);
        if (head > cursor) {
            try {
                CursorFile.write(cursorFile, head);
            } catch (final IOException ex) {
                throw new HaloDBException("Failed to persist cursor file " + cursorFile, ex);
            }
            cursor = head;
        }
        return head;
    }

    /** Applies each change onto the target database, adapting its checked exception. */
    private static final class ApplyConsumer implements ChangeConsumer {

        private final HaloDB target;

        ApplyConsumer(final HaloDB target) {
            this.target = target;
        }

        @Override
        public void onPut(final byte[] key, final byte[] value, final long sequenceNumber) throws IOException {
            try {
                target.put(key, value);
            } catch (final HaloDBException ex) {
                throw new IOException(ex);
            }
        }

        @Override
        public void onDelete(final byte[] key, final long sequenceNumber) throws IOException {
            try {
                target.delete(key);
            } catch (final HaloDBException ex) {
                throw new IOException(ex);
            }
        }
    }
}
