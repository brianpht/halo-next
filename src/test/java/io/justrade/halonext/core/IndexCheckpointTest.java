/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.justrade.halonext.index.OffHeapIndex;
import io.justrade.halonext.index.RecordLocation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IndexCheckpointTest {

    private static byte[] key(final int i) {
        return ("key-" + i).getBytes(StandardCharsets.UTF_8);
    }

    private static OffHeapIndex populated(final int count) {
        final OffHeapIndex index = new OffHeapIndex(4096, 8, 0.75f, new io.justrade.halonext.index.NativeAllocator());
        for (int i = 0; i < count; i++) {
            index.put(key(i), i % 3, 100 + i, 10 + i, i + 1L);
        }
        return index;
    }

    @Test
    void roundTripRebuildsEveryEntry(@TempDir final Path dir) throws Exception {
        final int count = 500;
        try (OffHeapIndex source = populated(count)) {
            IndexCheckpoint.write(dir, source, 777L);
        }

        try (OffHeapIndex target = new OffHeapIndex(4096, 8, 0.75f, new io.justrade.halonext.index.NativeAllocator())) {
            final IndexCheckpoint.Result result = IndexCheckpoint.load(dir, target, fileId -> true);
            assertNotNull(result);
            assertEquals(count, result.entryCount);
            assertEquals(777L, result.maxSequenceNumber);
            assertEquals(count, target.size());

            final RecordLocation loc = new RecordLocation();
            for (int i = 0; i < count; i++) {
                assertTrue(target.get(key(i), loc), "key " + i);
                assertEquals(i % 3, loc.fileId());
                assertEquals(100 + i, loc.valueOffset());
                assertEquals(10 + i, loc.valueSize());
                assertEquals(i + 1L, loc.sequenceNumber());
            }
        }
    }

    @Test
    void emptyIndexRoundTrips(@TempDir final Path dir) throws Exception {
        try (OffHeapIndex source = populated(0)) {
            IndexCheckpoint.write(dir, source, 1L);
        }
        try (OffHeapIndex target = new OffHeapIndex(16, 2, 0.75f, new io.justrade.halonext.index.NativeAllocator())) {
            final IndexCheckpoint.Result result = IndexCheckpoint.load(dir, target, fileId -> true);
            assertNotNull(result);
            assertEquals(0, result.entryCount);
            assertEquals(0, target.size());
        }
    }

    @Test
    void corruptedChunkIsRejected(@TempDir final Path dir) throws Exception {
        try (OffHeapIndex source = populated(300)) {
            IndexCheckpoint.write(dir, source, 9L);
        }
        // Flip a byte well past the header, inside the first chunk payload.
        final Path path = IndexCheckpoint.path(dir);
        final byte[] bytes = Files.readAllBytes(path);
        bytes[IndexCheckpoint.HEADER_LENGTH + IndexCheckpoint.CHUNK_HEADER_LENGTH + 4] ^= 0x5A;
        Files.write(path, bytes);

        try (OffHeapIndex target = new OffHeapIndex(4096, 8, 0.75f, new io.justrade.halonext.index.NativeAllocator())) {
            assertNull(IndexCheckpoint.load(dir, target, fileId -> true));
        }
    }

    @Test
    void unknownFileIdIsRejected(@TempDir final Path dir) throws Exception {
        try (OffHeapIndex source = populated(50)) {
            IndexCheckpoint.write(dir, source, 9L);
        }
        try (OffHeapIndex target = new OffHeapIndex(4096, 8, 0.75f, new io.justrade.halonext.index.NativeAllocator())) {
            // Reject file id 2, which is present in the data (i % 3), so the load must fail.
            assertNull(IndexCheckpoint.load(dir, target, fileId -> fileId != 2));
        }
    }

    @Test
    void missingCheckpointReturnsNull(@TempDir final Path dir) throws Exception {
        try (OffHeapIndex target = new OffHeapIndex(16, 2, 0.75f, new io.justrade.halonext.index.NativeAllocator())) {
            assertNull(IndexCheckpoint.load(dir, target, fileId -> true));
        }
    }
}
