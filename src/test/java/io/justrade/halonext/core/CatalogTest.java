/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.justrade.halonext.config.SyncLevel;
import io.justrade.halonext.file.FileNames;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CatalogTest {

    private static Map<Integer, long[]> collect(final Catalog catalog) {
        final Map<Integer, long[]> out = new HashMap<>();
        catalog.forEach((fileId, totalBytes, staleBytes) -> out.put(fileId, new long[] {totalBytes, staleBytes}));
        return out;
    }

    @Test
    void upsertUpdateAndForEach(@TempDir final Path dir) throws Exception {
        try (Catalog catalog = Catalog.open(dir, SyncLevel.METADATA)) {
            catalog.upsert(0, 100, 10);
            catalog.upsert(3, 300, 30);
            catalog.upsert(0, 150, 25); // update

            final Map<Integer, long[]> d = collect(catalog);
            assertEquals(2, d.size());
            assertEquals(150, d.get(0)[0]);
            assertEquals(25, d.get(0)[1]);
            assertEquals(300, d.get(3)[0]);
            assertEquals(30, d.get(3)[1]);
        }
    }

    @Test
    void removeReclaimsSlot(@TempDir final Path dir) throws Exception {
        try (Catalog catalog = Catalog.open(dir, SyncLevel.METADATA)) {
            catalog.upsert(0, 100, 0);
            catalog.upsert(1, 200, 0);
            catalog.remove(0);

            final Map<Integer, long[]> d = collect(catalog);
            assertEquals(1, d.size());
            assertTrue(d.containsKey(1));
            assertFalse(d.containsKey(0));

            // New file reuses the freed slot and is visible.
            catalog.upsert(2, 222, 0);
            final Map<Integer, long[]> d2 = collect(catalog);
            assertEquals(2, d2.size());
            assertEquals(222, d2.get(2)[0]);
        }
    }

    @Test
    void growsBeyondInitialCapacity(@TempDir final Path dir) throws Exception {
        final int n = Catalog.INITIAL_CAPACITY * 3 + 7;
        try (Catalog catalog = Catalog.open(dir, SyncLevel.METADATA)) {
            for (int i = 0; i < n; i++) {
                catalog.upsert(i, i * 10L, i);
            }
            final Map<Integer, long[]> d = collect(catalog);
            assertEquals(n, d.size());
            assertEquals((n - 1) * 10L, d.get(n - 1)[0]);
        }
    }

    @Test
    void persistsAcrossReopen(@TempDir final Path dir) throws Exception {
        try (Catalog catalog = Catalog.open(dir, SyncLevel.METADATA)) {
            catalog.upsert(0, 100, 10);
            catalog.upsert(5, 500, 50);
            catalog.remove(0);
            catalog.flush();
        }
        try (Catalog reopened = Catalog.open(dir, SyncLevel.METADATA)) {
            final Map<Integer, long[]> d = collect(reopened);
            assertEquals(1, d.size());
            assertEquals(500, d.get(5)[0]);
            assertEquals(50, d.get(5)[1]);

            reopened.upsert(9, 900, 0);
            assertEquals(2, collect(reopened).size());
        }
    }

    @Test
    void corruptSlotIsIgnoredOnReopen(@TempDir final Path dir) throws Exception {
        try (Catalog catalog = Catalog.open(dir, SyncLevel.METADATA)) {
            catalog.upsert(0, 100, 10);
            catalog.upsert(1, 200, 20);
            catalog.flush();
        }

        // Corrupt the body of the first slot (just after the header) on disk.
        final Path path = dir.resolve(FileNames.CATALOG_FILE);
        final int corruptAt = Catalog.HEADER_LENGTH + 8;
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            final ByteBuffer bb = ByteBuffer.allocate(1);
            channel.read(bb, corruptAt);
            bb.put(0, (byte) (bb.get(0) ^ 0xFF));
            bb.clear();
            channel.write(bb, corruptAt);
        }

        try (Catalog reopened = Catalog.open(dir, SyncLevel.METADATA)) {
            // Exactly one valid descriptor survives; the corrupted slot is dropped.
            assertEquals(1, collect(reopened).size());
        }
    }

    @Test
    void clearDropsAll(@TempDir final Path dir) throws Exception {
        try (Catalog catalog = Catalog.open(dir, SyncLevel.METADATA)) {
            catalog.upsert(0, 100, 10);
            catalog.upsert(1, 200, 20);
            catalog.clear();
            assertTrue(collect(catalog).isEmpty());

            catalog.upsert(2, 300, 30);
            final Map<Integer, long[]> d = collect(catalog);
            assertEquals(1, d.size());
            assertEquals(300, d.get(2)[0]);
        }
    }

    @Test
    void emptyOnFreshOpen(@TempDir final Path dir) throws Exception {
        try (Catalog catalog = Catalog.open(dir, SyncLevel.NONE)) {
            assertTrue(collect(catalog).isEmpty());
        }
    }
}
