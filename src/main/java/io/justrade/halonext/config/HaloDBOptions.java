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
    private SyncLevel dataSyncLevel = SyncLevel.DATA;
    private SyncLevel catalogSyncLevel = SyncLevel.METADATA;
    private boolean indexCheckpointEnabled = true;
    private boolean useMemoryPool;
    private int fixedKeySize;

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

    public SyncLevel getDataSyncLevel() {
        return dataSyncLevel;
    }

    /**
     * Durability level for data files. Controls what a data-file flush forces to
     * disk; defaults to {@link SyncLevel#DATA}. See {@link SyncLevel}.
     */
    public HaloDBOptions setDataSyncLevel(final SyncLevel dataSyncLevel) {
        this.dataSyncLevel = dataSyncLevel;
        return this;
    }

    public SyncLevel getCatalogSyncLevel() {
        return catalogSyncLevel;
    }

    /**
     * Durability level for the recovery-critical index and tombstone files.
     * Defaults to {@link SyncLevel#METADATA} so metadata survives independently of
     * the data files. Setting this weaker than {@link #getDataSyncLevel()} is not
     * recommended: recovery replays these files to rebuild the index.
     */
    public HaloDBOptions setCatalogSyncLevel(final SyncLevel catalogSyncLevel) {
        this.catalogSyncLevel = catalogSyncLevel;
        return this;
    }

    public boolean isIndexCheckpointEnabled() {
        return indexCheckpointEnabled;
    }

    /**
     * Writes an off-heap index checkpoint on clean close so the next open can rebuild
     * the index from one sequential read instead of replaying every index and
     * tombstone file (fast recovery). Enabled by default. A dirty shutdown or any
     * checkpoint mismatch always falls back to the authoritative full replay, so this
     * never affects correctness; disable it only to avoid the small close-time cost of
     * serializing the index. See docs/decisions/0011-fast-recovery.md.
     */
    public HaloDBOptions setIndexCheckpointEnabled(final boolean indexCheckpointEnabled) {
        this.indexCheckpointEnabled = indexCheckpointEnabled;
        return this;
    }

    public boolean isUseMemoryPool() {
        return useMemoryPool;
    }

    /**
     * Allocates index entries from fixed-slot memory-pool chunks instead of a malloc
     * per key, giving predictable memory and zero fragmentation. Requires a
     * {@link #setFixedKeySize(int) fixedKeySize} that bounds every key; enable only for
     * workloads with a uniform, known key length. Defaults to off (the chained
     * strategy, which accepts any key length in [1, 255]).
     */
    public HaloDBOptions setUseMemoryPool(final boolean useMemoryPool) {
        this.useMemoryPool = useMemoryPool;
        return this;
    }

    public int getFixedKeySize() {
        return fixedKeySize;
    }

    /**
     * Maximum key size, in bytes, for the memory-pool index strategy (see
     * {@link #setUseMemoryPool(boolean)}). Every key must fit in this many bytes; a
     * longer key is rejected. Ignored when the memory pool is off.
     */
    public HaloDBOptions setFixedKeySize(final int fixedKeySize) {
        this.fixedKeySize = fixedKeySize;
        return this;
    }
}
