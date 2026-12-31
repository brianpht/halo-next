/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.index;

/**
 * Default segment strategy: each entry is a right-sized native allocation freed
 * individually on remove. Keys may be any length in {@code [1, 255]}.
 */
final class ChainedIndexSegment extends AbstractIndexSegment {

    private final NativeAllocator allocator;

    ChainedIndexSegment(final NativeAllocator allocator, final int initialCapacity, final float loadFactor) {
        super(allocator, initialCapacity, loadFactor);
        this.allocator = allocator;
    }

    @Override
    long allocateEntry(final int keyLength) {
        return allocator.allocate(ENTRY_KEY + keyLength);
    }

    @Override
    void freeEntry(final long address, final int keyLength) {
        allocator.free(address, ENTRY_KEY + keyLength);
    }
}
