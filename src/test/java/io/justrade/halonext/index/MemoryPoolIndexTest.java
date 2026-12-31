/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

class MemoryPoolIndexTest {

    private static final int FIXED_KEY_SIZE = 16;

    private static byte[] key(final int i) {
        return ("key-" + i).getBytes(StandardCharsets.UTF_8);
    }

    private static OffHeapIndex poolIndex(final long numberOfRecords) {
        return new OffHeapIndex(numberOfRecords, 8, 0.75f, new NativeAllocator(), true, FIXED_KEY_SIZE);
    }

    @Test
    void putGetOverwriteRemoveWithPool() {
        try (OffHeapIndex index = poolIndex(1024)) {
            final RecordLocation loc = new RecordLocation();

            assertFalse(index.get(key(1), loc));
            assertTrue(index.put(key(1), 3, 100, 50, 7L));
            assertTrue(index.get(key(1), loc));
            assertEquals(3, loc.fileId());
            assertEquals(100, loc.valueOffset());
            assertEquals(50, loc.valueSize());
            assertEquals(7L, loc.sequenceNumber());
            assertEquals(1, index.size());

            // Overwrite returns false (existing key) and updates the location.
            assertFalse(index.put(key(1), 4, 200, 60, 8L));
            assertTrue(index.get(key(1), loc));
            assertEquals(4, loc.fileId());
            assertEquals(8L, loc.sequenceNumber());

            assertTrue(index.remove(key(1)));
            assertFalse(index.get(key(1), loc));
            assertEquals(0, index.size());
        }
    }

    @Test
    void growthAndSlotReuseAcrossManyKeys() {
        final int n = 5000;
        try (OffHeapIndex index = poolIndex(64)) {
            for (int i = 0; i < n; i++) {
                assertTrue(index.put(key(i), i, i * 10, 1, i), "insert " + i);
            }
            assertEquals(n, index.size());

            final RecordLocation loc = new RecordLocation();
            for (int i = 0; i < n; i++) {
                assertTrue(index.get(key(i), loc), "get " + i);
                assertEquals(i, loc.fileId());
            }

            // Remove half, then reinsert to exercise free-slot recycling.
            for (int i = 0; i < n; i += 2) {
                assertTrue(index.remove(key(i)));
            }
            assertEquals(n / 2, index.size());
            for (int i = 0; i < n; i += 2) {
                assertTrue(index.put(key(i), i, i * 10, 1, i), "reinsert " + i);
            }
            assertEquals(n, index.size());
            for (int i = 0; i < n; i++) {
                assertTrue(index.get(key(i), loc), "final get " + i);
            }
        }
    }

    @Test
    void bufferBasedGetAndReplaceMatchArrayPath() {
        try (OffHeapIndex index = poolIndex(1024)) {
            final byte[] key = key(42);
            index.put(key, 2, 500, 30, 11L);

            final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(key.length + 5));
            buffer.putBytes(5, key);

            final RecordLocation loc = new RecordLocation();
            assertTrue(index.get(buffer, 5, key.length, loc));
            assertEquals(2, loc.fileId());
            assertEquals(11L, loc.sequenceNumber());

            // Replace only if the sequence still matches.
            assertFalse(index.replace(buffer, 5, key.length, 99L, 3, 600, 30, 12L), "stale expected seq");
            assertTrue(index.replace(buffer, 5, key.length, 11L, 3, 600, 30, 12L));
            assertTrue(index.get(key, loc));
            assertEquals(3, loc.fileId());
            assertEquals(600, loc.valueOffset());
            assertEquals(12L, loc.sequenceNumber());
        }
    }

    @Test
    void keyLongerThanFixedSizeIsRejected() {
        try (OffHeapIndex index = poolIndex(64)) {
            final byte[] tooLong = new byte[FIXED_KEY_SIZE + 1];
            assertThrows(IllegalArgumentException.class, () -> index.put(tooLong, 1, 0, 1, 1L));
        }
    }

    @Test
    void poolRequiresPositiveFixedKeySize() {
        assertThrows(
                IllegalArgumentException.class, () -> new OffHeapIndex(64, 8, 0.75f, new NativeAllocator(), true, 0));
    }
}
