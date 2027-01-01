/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.api;

import io.justrade.halonext.core.ChangeConsumer;

/**
 * A source of replication change deltas. Abstracts over a local {@link HaloDB} and a
 * remote source reached over the wire, so {@link Follower} and {@link ReplayMerge} drive
 * both the same way. A local engine implements this directly; a cross-process client
 * wraps a network connection behind the same two methods.
 */
public interface ChangeSource {

    /**
     * The source head sequence number (latest assigned), used to measure lag without
     * applying a delta.
     *
     * @return the head sequence, or 0 on a fresh source.
     * @throws HaloDBException if the head cannot be obtained (for example a network error).
     */
    long headSequenceNumber() throws HaloDBException;

    /**
     * Streams the change delta at or after {@code fromSequence} to {@code consumer} and
     * returns the source head sequence at the start of the call (the next resume cursor).
     *
     * @param fromSequence the lowest source sequence number to include.
     * @param consumer receives put and delete events.
     * @return the source head sequence at the start of the replay.
     * @throws HaloDBException if the replay fails.
     */
    long replayFrom(long fromSequence, ChangeConsumer consumer) throws HaloDBException;
}
