/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.index;

import org.agrona.DirectBuffer;

/**
 * Off-heap, segmented hash index from a byte-array key to a {@link RecordLocation}
 * (fileId, valueOffset, valueSize, sequenceNumber). All keys and metadata live in
 * native memory to keep GC pressure near zero.
 *
 * <p>Segments are power-of-two in count (at least {@code 2 x availableProcessors()})
 * and selected from the high bits of the key hash; buckets within a segment are
 * selected from the low bits. Each segment carries its own spin lock, so readers
 * and writers contend only within a segment.
 *
 * <p>Keys may be 1..255 bytes. {@link #get} fills a caller-provided
 * {@link RecordLocation} and is allocation-free.
 */
public final class OffHeapIndex implements AutoCloseable {

    private static final float DEFAULT_LOAD_FACTOR = 0.75f;
    private static final int MIN_SEGMENT_CAPACITY = 16;

    private final AbstractIndexSegment[] segments;
    private final int segmentShift;
    private final int segmentMask;
    private final NativeAllocator allocator;

    public OffHeapIndex(final long numberOfRecords) {
        this(numberOfRecords, false, 0);
    }

    public OffHeapIndex(final long numberOfRecords, final boolean useMemoryPool, final int fixedKeySize) {
        this(
                numberOfRecords,
                defaultSegmentCount(),
                DEFAULT_LOAD_FACTOR,
                new NativeAllocator(),
                useMemoryPool,
                fixedKeySize);
    }

    public OffHeapIndex(
            final long numberOfRecords,
            final int segmentCount,
            final float loadFactor,
            final NativeAllocator allocator) {
        this(numberOfRecords, segmentCount, loadFactor, allocator, false, 0);
    }

    public OffHeapIndex(
            final long numberOfRecords,
            final int segmentCount,
            final float loadFactor,
            final NativeAllocator allocator,
            final boolean useMemoryPool,
            final int fixedKeySize) {
        if (useMemoryPool && fixedKeySize < 1) {
            throw new IllegalArgumentException("useMemoryPool requires fixedKeySize >= 1, was " + fixedKeySize);
        }
        final int count = Math.max(2, roundUpPowerOfTwo(segmentCount));
        this.allocator = allocator;
        this.segments = new AbstractIndexSegment[count];
        this.segmentShift = 64 - Integer.numberOfTrailingZeros(count);
        this.segmentMask = count - 1;
        final int perSegment = perSegmentCapacity(numberOfRecords, count, loadFactor);
        for (int i = 0; i < count; i++) {
            segments[i] = useMemoryPool
                    ? new MemoryPoolIndexSegment(allocator, perSegment, loadFactor, fixedKeySize)
                    : new ChainedIndexSegment(allocator, perSegment, loadFactor);
        }
    }

    /** Inserts or overwrites the location for {@code key}. Returns true if the key was new. */
    public boolean put(
            final byte[] key, final int fileId, final int valueOffset, final int valueSize, final long sequenceNumber) {
        final long hash = Hashing64.hash(key);
        return segmentFor(hash).put(key, hash, fileId, valueOffset, valueSize, sequenceNumber, false);
    }

    /** Inserts only if absent. Returns true if the key was inserted. */
    public boolean putIfAbsent(
            final byte[] key, final int fileId, final int valueOffset, final int valueSize, final long sequenceNumber) {
        final long hash = Hashing64.hash(key);
        return segmentFor(hash).put(key, hash, fileId, valueOffset, valueSize, sequenceNumber, true);
    }

    /**
     * Overwrites only if the current entry's sequence number equals
     * {@code expectedSequenceNumber}. Used by compaction to update a location iff the
     * migrated version is still current. Returns true if replaced.
     */
    public boolean replace(
            final byte[] key,
            final long expectedSequenceNumber,
            final int fileId,
            final int valueOffset,
            final int valueSize,
            final long newSequenceNumber) {
        final long hash = Hashing64.hash(key);
        return segmentFor(hash)
                .replace(key, hash, expectedSequenceNumber, fileId, valueOffset, valueSize, newSequenceNumber);
    }

    /**
     * Allocation-free conditional overwrite whose key lives in a direct buffer region.
     * Relocates a record only if the migrated version is still current. Returns true if
     * replaced.
     */
    public boolean replace(
            final DirectBuffer keyBuffer,
            final int keyOffset,
            final int keyLength,
            final long expectedSequenceNumber,
            final int fileId,
            final int valueOffset,
            final int valueSize,
            final long newSequenceNumber) {
        final long hash = Hashing64.hash(keyBuffer, keyOffset, keyLength);
        return segmentFor(hash)
                .replace(
                        keyBuffer,
                        keyOffset,
                        keyLength,
                        hash,
                        expectedSequenceNumber,
                        fileId,
                        valueOffset,
                        valueSize,
                        newSequenceNumber);
    }

    /** Fills {@code dst} with the location for {@code key}. Returns true if found. */
    public boolean get(final byte[] key, final RecordLocation dst) {
        final long hash = Hashing64.hash(key);
        return segmentFor(hash).get(key, hash, dst);
    }

    /**
     * Allocation-free lookup whose key lives in a direct buffer region (fileId,
     * valueOffset etc. filled into {@code dst}). Used by compaction to resolve a
     * record without copying its key to the heap.
     */
    public boolean get(
            final DirectBuffer keyBuffer, final int keyOffset, final int keyLength, final RecordLocation dst) {
        final long hash = Hashing64.hash(keyBuffer, keyOffset, keyLength);
        return segmentFor(hash).get(keyBuffer, keyOffset, keyLength, hash, dst);
    }

    public boolean containsKey(final byte[] key) {
        final long hash = Hashing64.hash(key);
        return segmentFor(hash).containsKey(key, hash);
    }

    public boolean remove(final byte[] key) {
        final long hash = Hashing64.hash(key);
        return segmentFor(hash).remove(key, hash);
    }

    public long size() {
        long total = 0;
        for (final AbstractIndexSegment segment : segments) {
            total += segment.size();
        }
        return total;
    }

    /** Visits every live entry across all segments. Allocation-free per entry. */
    public void forEach(final IndexEntryConsumer consumer) {
        for (final AbstractIndexSegment segment : segments) {
            segment.forEach(consumer);
        }
    }

    /** Frees every entry in every segment, leaving an empty index ready for reuse. */
    public void clear() {
        for (final AbstractIndexSegment segment : segments) {
            segment.clear();
        }
    }

    public long allocatedBytes() {
        return allocator.allocatedBytes();
    }

    @Override
    public void close() {
        for (final AbstractIndexSegment segment : segments) {
            segment.close();
        }
    }

    private AbstractIndexSegment segmentFor(final long hash) {
        return segments[(int) ((hash >>> segmentShift) & segmentMask)];
    }

    private static int defaultSegmentCount() {
        return Math.max(2, roundUpPowerOfTwo(Runtime.getRuntime().availableProcessors() * 2));
    }

    private static int perSegmentCapacity(final long numberOfRecords, final int segmentCount, final float loadFactor) {
        final long target = (long) Math.ceil(numberOfRecords / (double) segmentCount / loadFactor);
        final long bounded = Math.min(Math.max(target, MIN_SEGMENT_CAPACITY), AbstractIndexSegment.MAX_TABLE_SIZE);
        return roundUpPowerOfTwo((int) bounded);
    }

    private static int roundUpPowerOfTwo(final int value) {
        if (value <= 1) {
            return 1;
        }
        final int highest = Integer.highestOneBit(value);
        return highest == value ? value : highest << 1;
    }
}
