/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.justrade.halonext.compaction.CompactionAgent;
import io.justrade.halonext.compaction.RateLimiter;
import io.justrade.halonext.config.HaloDBOptions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** End-to-end engine tests for the fixed-slot memory-pool index strategy. */
class MemoryPoolIT {

    private static byte[] key(final int i) {
        return String.format("k%07d", i).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] value(final int i, final int round) {
        return ("value-" + i + "-r" + round).getBytes(StandardCharsets.UTF_8);
    }

    private static HaloDBOptions options() {
        return new HaloDBOptions()
                .setUseMemoryPool(true)
                .setFixedKeySize(8)
                .setMaxFileSize(512)
                .setMaxTombstoneFileSize(256)
                .setNumberOfRecords(4096)
                .setCompactionThresholdPerFile(0.5)
                .setCompactionEnabled(false);
    }

    @Test
    void putGetDeleteAndReopenWithMemoryPool(@TempDir final Path dir) throws Exception {
        final int n = 500;
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            for (int i = 0; i < n; i++) {
                engine.put(key(i), value(i, 0));
            }
            for (int i = 0; i < n; i++) {
                engine.put(key(i), value(i, 1)); // overwrite
            }
            for (int i = 0; i < n; i += 5) {
                engine.delete(key(i));
            }

            assertState(engine, n);
        }

        // Recovery rebuilds the pool-backed index from the index files.
        try (HaloEngine reopened = HaloEngine.open(dir, options())) {
            assertState(reopened, n);
        }
    }

    @Test
    void compactionMigratesPoolBackedRecords(@TempDir final Path dir) throws Exception {
        final int n = 400;
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            for (int i = 0; i < n; i++) {
                engine.put(key(i), value(i, 0));
            }
            for (int i = 0; i < n; i++) {
                engine.put(key(i), value(i, 1)); // overwrite -> old files become stale
            }

            final CompactionAgent agent = new CompactionAgent(engine, new RateLimiter(0));
            while (agent.doWork() > 0) {
                // drain
            }
            assertTrue(engine.isCompactionComplete());

            assertEquals(n, engine.size());
            for (int i = 0; i < n; i++) {
                assertArrayEquals(value(i, 1), engine.get(key(i)), "key " + i);
            }
        }
    }

    private static void assertState(final HaloEngine engine, final int n) throws Exception {
        int expected = 0;
        for (int i = 0; i < n; i++) {
            if (i % 5 == 0) {
                assertNull(engine.get(key(i)), "deleted key " + i);
            } else {
                assertArrayEquals(value(i, 1), engine.get(key(i)), "key " + i);
                expected++;
            }
        }
        assertEquals(expected, engine.size());
    }
}
