/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import java.io.IOException;

/**
 * Receives change events from {@link HaloEngine#replayFrom}. Used to feed a replica,
 * an incremental backup, or a change-data-capture consumer. This is a cold-path
 * callback: the key and value arrays are freshly allocated per event and the
 * consumer may retain them.
 *
 * <p>Events are delivered as a state delta that brings a replica consistent as of
 * the requested {@code fromSequence} up to the engine's current state: the latest
 * surviving value of each changed key via {@link #onPut}, and a {@link #onDelete}
 * for each key whose newest change at or after {@code fromSequence} is a delete.
 */
public interface ChangeConsumer {

    /**
     * A key's latest value (at or after the requested sequence) survives and should
     * be applied to the replica.
     *
     * @param key the record key.
     * @param value the record value.
     * @param sequenceNumber the source sequence number of this version.
     * @throws IOException if the consumer fails to apply the event.
     */
    void onPut(byte[] key, byte[] value, long sequenceNumber) throws IOException;

    /**
     * A key was deleted (and not re-added) at or after the requested sequence and
     * should be removed from the replica.
     *
     * @param key the deleted key.
     * @param sequenceNumber the source sequence number of the delete.
     * @throws IOException if the consumer fails to apply the event.
     */
    void onDelete(byte[] key, long sequenceNumber) throws IOException;
}
