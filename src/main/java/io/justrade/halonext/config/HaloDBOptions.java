/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.config;

/**
 * Tuning knobs for the engine. Fluent setters return {@code this}. Defaults favor
 * correctness and durability; tune per deployment (see /docs/decisions).
 */
public final class HaloDBOptions {

    private int maxFileSize = 1 << 30;
    private int maxTombstoneFileSize = 64 * 1024 * 1024;
    private long flushDataSizeBytes = -1;
    private boolean syncWrite;
    private long numberOfRecords = 1_000_000;
    private double compactionThresholdPerFile = 0.75;
    private long compactionJobRate = 1 << 30;
    private boolean compactionEnabled = true;
    private boolean cleanUpInMemoryIndexOnClose = true;
    private boolean markFileEnabled = true;
    private long markFileTimeoutMs = 10_000;

    public int getMaxFileSize() {
        return maxFileSize;
    }

    public HaloDBOptions setMaxFileSize(final int maxFileSize) {
        this.maxFileSize = maxFileSize;
        return this;
    }

    public int getMaxTombstoneFileSize() {
        return maxTombstoneFileSize;
    }

    public HaloDBOptions setMaxTombstoneFileSize(final int maxTombstoneFileSize) {
        this.maxTombstoneFileSize = maxTombstoneFileSize;
        return this;
    }

    public long getFlushDataSizeBytes() {
        return flushDataSizeBytes;
    }

    public HaloDBOptions setFlushDataSizeBytes(final long flushDataSizeBytes) {
        this.flushDataSizeBytes = flushDataSizeBytes;
        return this;
    }

    public boolean isSyncWrite() {
        return syncWrite;
    }

    public HaloDBOptions setSyncWrite(final boolean syncWrite) {
        this.syncWrite = syncWrite;
        return this;
    }

    public long getNumberOfRecords() {
        return numberOfRecords;
    }

    public HaloDBOptions setNumberOfRecords(final long numberOfRecords) {
        this.numberOfRecords = numberOfRecords;
        return this;
    }

    public double getCompactionThresholdPerFile() {
        return compactionThresholdPerFile;
    }

    public HaloDBOptions setCompactionThresholdPerFile(final double compactionThresholdPerFile) {
        this.compactionThresholdPerFile = compactionThresholdPerFile;
        return this;
    }

    public long getCompactionJobRate() {
        return compactionJobRate;
    }

    public HaloDBOptions setCompactionJobRate(final long compactionJobRate) {
        this.compactionJobRate = compactionJobRate;
        return this;
    }

    public boolean isCompactionEnabled() {
        return compactionEnabled;
    }

    public HaloDBOptions setCompactionEnabled(final boolean compactionEnabled) {
        this.compactionEnabled = compactionEnabled;
        return this;
    }

    public boolean isCleanUpInMemoryIndexOnClose() {
        return cleanUpInMemoryIndexOnClose;
    }

    public HaloDBOptions setCleanUpInMemoryIndexOnClose(final boolean cleanUpInMemoryIndexOnClose) {
        this.cleanUpInMemoryIndexOnClose = cleanUpInMemoryIndexOnClose;
        return this;
    }

    public boolean isMarkFileEnabled() {
        return markFileEnabled;
    }

    /**
     * Enables the liveness mark file that rejects a second engine opening the same
     * directory while one is still live. Disable only for in-process crash-recovery
     * simulations that intentionally abandon an engine and reopen the same directory.
     */
    public HaloDBOptions setMarkFileEnabled(final boolean markFileEnabled) {
        this.markFileEnabled = markFileEnabled;
        return this;
    }

    public long getMarkFileTimeoutMs() {
        return markFileTimeoutMs;
    }

    /**
     * Activity timeout for the mark file heartbeat. A mark file whose heartbeat is
     * older than this is treated as stale (crashed or cleanly closed) and reclaimed
     * on open.
     */
    public HaloDBOptions setMarkFileTimeoutMs(final long markFileTimeoutMs) {
        this.markFileTimeoutMs = markFileTimeoutMs;
        return this;
    }
}
