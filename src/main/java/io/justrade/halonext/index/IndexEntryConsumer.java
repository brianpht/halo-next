/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.index;

/**
 * Allocation-free visitor over every live entry in the off-heap index. Used to
 * serialize the index into a recovery checkpoint (see
 * {@code io.justrade.halonext.core.IndexCheckpoint}).
 *
 * <p>The {@code key} array is a shared scratch buffer owned by the index: only the
 * first {@code keyLength} bytes are meaningful, and the contents are valid only for
 * the duration of the call. Implementations that need to retain the key MUST copy
 * it before returning.
 */
@FunctionalInterface
public interface IndexEntryConsumer {

    void accept(byte[] key, int keyLength, int fileId, int valueOffset, int valueSize, long sequenceNumber);
}
