/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.justrade.halonext.compaction.CompactionAgent;
import io.justrade.halonext.compaction.RateLimiter;
import io.justrade.halonext.config.HaloDBOptions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CatalogIT {

    private static byte[] key(final int i) {
        return ("key-" + i).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] value(final int i, final int round) {
        return ("value-" + i + "-round-" + round + "-payload").getBytes(StandardCharsets.UTF_8);
    }

    private static HaloDBOptions options() {
        return new HaloDBOptions()
                .setMaxFileSize(256)
                .setMaxTombstoneFileSize(128)
                .setNumberOfRecords(2048)
                .setCompactionThresholdPerFile(0.5)
                .setCompactionEnabled(false);
    }

    private static Map<Integer, long[]> descriptors(final HaloEngine engine) {
        final Map<Integer, long[]> out = new HashMap<>();
        engine.forEachFileDescriptor(
                (fileId, totalBytes, staleBytes) -> out.put(fileId, new long[] {totalBytes, staleBytes}));
        return out;
    }

    @Test
    void descriptorSetMatchesDataFiles(@TempDir final Path dir) throws Exception {
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            for (int i = 0; i < 100; i++) {
                engine.put(key(i), value(i, 0));
            }
            final Map<Integer, long[]> d = descriptors(engine);
            assertEquals(engine.numberOfDataFiles(), d.size(), "one descriptor per open data file");

            long totalBytes = 0;
            for (final long[] v : d.values()) {
                totalBytes += v[0];
            }
            assertTrue(totalBytes > 0, "descriptors should report non-zero total bytes");
        }
    }

    @Test
    void overwriteIsReflectedAsStale(@TempDir final Path dir) throws Exception {
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            for (int i = 0; i < 50; i++) {
                engine.put(key(i), value(i, 0));
            }
            for (int i = 0; i < 50; i++) {
                engine.put(key(i), value(i, 1)); // overwrite -> old versions become stale
            }
            long staleSum = 0;
            for (final long[] v : descriptors(engine).values()) {
                staleSum += v[1];
            }
            assertEquals(engine.totalStaleBytes(), staleSum, "per-file stale should sum to engine totalStaleBytes");
            assertTrue(staleSum > 0, "overwrites should produce stale bytes");
        }
    }

    @Test
    void catalogPersistsAndReopens(@TempDir final Path dir) throws Exception {
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            for (int i = 0; i < 80; i++) {
                engine.put(key(i), value(i, 0));
            }
        }
        assertTrue(Files.exists(dir.resolve("CATALOG")), "CATALOG file should be written on close");

        try (HaloEngine reopened = HaloEngine.open(dir, options())) {
            assertEquals(reopened.numberOfDataFiles(), descriptors(reopened).size(), "descriptors rebuilt on open");
            assertEquals(80, reopened.size());
        }
    }

    @Test
    void retiredFilesAreRemovedFromCatalog(@TempDir final Path dir) throws Exception {

        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            for (int i = 0; i < 60; i++) {
                engine.put(key(i), value(i, 0));
            }
            // Overwrite everything, making old rolled files fully stale and compaction-eligible.
            for (int i = 0; i < 60; i++) {
                engine.put(key(i), value(i, 1));
            }

            final CompactionAgent agent = new CompactionAgent(engine, new RateLimiter(0));
            while (!engine.isCompactionComplete()) {
                if (agent.doWork() == 0) {
                    break;
                }
            }

            // The catalog still mirrors exactly the set of open data files after retirement.
            assertEquals(engine.numberOfDataFiles(), descriptors(engine).size());
            assertEquals(60, engine.size());
        }
    }

    @Test
    void snapshotIncludesCatalogAndOpensConsistently(@TempDir final Path dir) throws Exception {
        final Path snapshotDir;
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            for (int i = 0; i < 80; i++) {
                engine.put(key(i), value(i, 0));
            }
            assertTrue(engine.snapshot());
            snapshotDir = engine.getSnapshotDirectory();
            assertTrue(Files.exists(snapshotDir.resolve("CATALOG")), "snapshot carries the catalog file");
        }

        try (HaloEngine fromSnapshot = HaloEngine.open(snapshotDir, options())) {
            assertEquals(80, fromSnapshot.size(), "snapshot opens as a consistent engine");
            assertEquals(
                    fromSnapshot.numberOfDataFiles(),
                    descriptors(fromSnapshot).size(),
                    "catalog descriptors reconciled to the data files");
        }
    }
}
