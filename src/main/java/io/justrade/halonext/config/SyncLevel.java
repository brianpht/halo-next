/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.config;

import java.io.IOException;
import java.nio.channels.FileChannel;

/**
 * Durability level applied when a file is flushed, mirroring the Aeron Archive
 * {@code file.sync.level}. It controls <em>what</em> a flush forces to stable
 * storage; {@code syncWrite} / {@code flushDataSizeBytes} control <em>when</em> a
 * flush happens.
 *
 * <ul>
 *   <li>{@link #NONE} - writes reach the OS page cache only; a flush forces
 *       nothing. Fastest, but data already reported as written can be lost on
 *       power failure.
 *   <li>{@link #DATA} - a flush forces dirty data pages to disk
 *       ({@code force(false)}), but not necessarily the file-length metadata.
 *   <li>{@link #METADATA} - a flush forces data pages and file metadata to disk
 *       ({@code force(true)}). Safest; the default for recovery-critical files.
 * </ul>
 */
public enum SyncLevel {
    NONE(0),
    DATA(1),
    METADATA(2);

    private final int level;

    SyncLevel(final int level) {
        this.level = level;
    }

    public int level() {
        return level;
    }

    /**
     * Applies this durability level to {@code channel}. A no-op for {@link #NONE}.
     *
     * @param channel the channel to flush.
     * @throws IOException if the underlying force fails.
     */
    public void force(final FileChannel channel) throws IOException {
        if (this == NONE) {
            return;
        }
        channel.force(this == METADATA);
    }
}
