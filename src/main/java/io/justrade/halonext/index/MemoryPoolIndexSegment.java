/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.index;

/**
 * Fixed-slot memory-pool segment strategy (HaloDB's {@code SegmentWithMemoryPool}
 * analogue). Entries are carved from preallocated native chunks of uniform slots
 * rather than malloc'd per key, giving predictable memory use and zero
 * fragmentation. Freed slots are recycled through an intrusive free list threaded
 * on the entry's {@code next} field, so allocation and free are allocation-free.
 *
 * <p>Every key must fit in {@code fixedKeySize} bytes; a longer key is rejected.
 * Choose this strategy with {@code useMemoryPool} and a {@code fixedKeySize} that
 * matches the workload's uniform key length.
 */
final class MemoryPoolIndexSegment extends AbstractIndexSegment {

    private static final int TARGET_CHUNK_BYTES = 1 << 20;

    private final NativeAllocator allocator;
    private final int fixedKeySize;
    private final int slotSize;
    private final long chunkSize;

    private long[] chunkAddresses = new long[8];
    private int chunkCount;
    private long currentChunkAddr;
    private long currentChunkOffset;
    private long freeListHead;

    MemoryPoolIndexSegment(
            final NativeAllocator allocator,
            final int initialCapacity,
            final float loadFactor,
            final int fixedKeySize) {
        super(allocator, initialCapacity, loadFactor);
        if (fixedKeySize < 1) {
            throw new IllegalArgumentException("fixedKeySize must be >= 1, was " + fixedKeySize);
        }
        this.allocator = allocator;
        this.fixedKeySize = fixedKeySize;
        this.slotSize = ENTRY_KEY + fixedKeySize;
        final int slotsPerChunk = Math.max(1, TARGET_CHUNK_BYTES / slotSize);
        this.chunkSize = (long) slotsPerChunk * slotSize;
    }

    @Override
    long allocateEntry(final int keyLength) {
        if (keyLength > fixedKeySize) {
            throw new IllegalArgumentException("key size " + keyLength + " exceeds fixedKeySize " + fixedKeySize);
        }
        if (freeListHead != 0) {
            final long slot = freeListHead;
            freeListHead = Mem.getLong(slot + ENTRY_NEXT);
            return slot;
        }
        if (currentChunkAddr == 0 || currentChunkOffset + slotSize > chunkSize) {
            newChunk();
        }
        final long slot = currentChunkAddr + currentChunkOffset;
        currentChunkOffset += slotSize;
        return slot;
    }

    @Override
    void freeEntry(final long address, final int keyLength) {
        Mem.putLong(address + ENTRY_NEXT, freeListHead);
        freeListHead = address;
    }

    @Override
    void releaseAllEntries() {
        releaseChunks();
    }

    private void newChunk() {
        if (chunkCount == chunkAddresses.length) {
            final long[] grown = new long[chunkAddresses.length * 2];
            System.arraycopy(chunkAddresses, 0, grown, 0, chunkAddresses.length);
            chunkAddresses = grown;
        }
        final long addr = allocator.allocateZeroed(chunkSize);
        chunkAddresses[chunkCount++] = addr;
        currentChunkAddr = addr;
        currentChunkOffset = 0;
    }

    private void releaseChunks() {
        for (int i = 0; i < chunkCount; i++) {
            allocator.free(chunkAddresses[i], chunkSize);
            chunkAddresses[i] = 0;
        }
        chunkCount = 0;
        currentChunkAddr = 0;
        currentChunkOffset = 0;
        freeListHead = 0;
    }
}
