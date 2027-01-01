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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Covers the incremental (delta-scaled) change feed of Sprint 3. */
class IncrementalFeedIT {

    private static byte[] key(final int i) {
        return ("key-" + i).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] value(final int i, final int round) {
        return ("value-" + i + "-r" + round + "-payload-xxxxxxxxxxxxxxxxxxxx").getBytes(StandardCharsets.UTF_8);
    }

    /** Small files so each handful of records rolls a new data file. */
    private static HaloDBOptions options() {
        return new HaloDBOptions()
                .setMaxFileSize(256)
                .setMaxTombstoneFileSize(128)
                .setNumberOfRecords(4096)
                .setCompactionEnabled(false);
    }

    private static ChangeConsumer applyTo(final HaloEngine follower) {
        return new ChangeConsumer() {
            @Override
            public void onPut(final byte[] k, final byte[] v, final long seq) throws IOException {
                follower.put(k, v);
            }

            @Override
            public void onDelete(final byte[] k, final long seq) throws IOException {
                follower.delete(k);
            }
        };
    }

    private static ChangeConsumer countPuts(final int[] putCount) {
        return new ChangeConsumer() {
            @Override
            public void onPut(final byte[] k, final byte[] v, final long seq) {
                putCount[0]++;
            }

            @Override
            public void onDelete(final byte[] k, final long seq) {}
        };
    }

    @Test
    void incrementalReplayScansOnlyRelevantFiles(@TempDir final Path dir) throws Exception {
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            for (int i = 0; i < 200; i++) {
                engine.put(key(i), value(i, 0));
            }
            // The small file size forces many data files; the dataset spans many files.
            assertTrue(engine.snapshotFileIds().length > 5, "dataset should span many files");
            final int totalFiles = engine.snapshotFileIds().length;

            // A first full replay must scan every data file.
            final int[] fullPuts = {0};
            final long head = engine.replayFrom(1, countPuts(fullPuts));
            assertEquals(200, fullPuts[0]);
            assertEquals(totalFiles, engine.lastReplayFilesScanned());

            // A couple of new writes after the cursor land in the current (or a fresh) file.
            engine.put(key(0), value(0, 1));
            engine.put(key(1), value(1, 1));

            // The incremental replay from head+1 must read only the file(s) holding the delta,
            // far fewer than the whole dataset.
            final int[] deltaPuts = {0};
            engine.replayFrom(head + 1, countPuts(deltaPuts));
            assertEquals(2, deltaPuts[0], "only the two updated keys are delivered");
            assertTrue(
                    engine.lastReplayFilesScanned() <= 2,
                    "incremental replay scanned " + engine.lastReplayFilesScanned() + " files, expected <= 2");
        }
    }

    @Test
    void skippingPreservesConvergence(@TempDir final Path aDir, @TempDir final Path bDir) throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        try (HaloEngine source = HaloEngine.open(aDir, options());
                HaloEngine replica = HaloEngine.open(bDir, options())) {

            for (int i = 0; i < 120; i++) {
                final byte[] v = value(i, 0);
                source.put(key(i), v);
                oracle.put(i, v);
            }
            final long head1 = source.replayFrom(1, applyTo(replica));

            // Mutate a few old keys (in already-rolled files) and delete one.
            for (final int i : new int[] {3, 50, 119}) {
                final byte[] v = value(i, 2);
                source.put(key(i), v);
                oracle.put(i, v);
            }
            source.delete(key(7));
            oracle.remove(7);

            source.replayFrom(head1 + 1, applyTo(replica));

            assertEquals(oracle.size(), replica.size(), "replica live count");
            for (final Map.Entry<Integer, byte[]> e : oracle.entrySet()) {
                assertArrayEquals(e.getValue(), replica.get(key(e.getKey())), "key " + e.getKey());
            }
            assertNull(replica.get(key(7)), "delete propagates despite file skipping");
        }
    }

    @Test
    void feedConvergesAfterCompactionMigratesRecords(@TempDir final Path aDir, @TempDir final Path bDir)
            throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        try (HaloEngine source = HaloEngine.open(aDir, options());
                HaloEngine replica = HaloEngine.open(bDir, options())) {

            for (int i = 0; i < 80; i++) {
                final byte[] v = value(i, 0);
                source.put(key(i), v);
                oracle.put(i, v);
            }
            // Overwrite everything so old rolled files go fully stale and compaction-eligible;
            // live records migrate into fresh compaction files (keeping their sequence numbers).
            for (int i = 0; i < 80; i++) {
                final byte[] v = value(i, 1);
                source.put(key(i), v);
                oracle.put(i, v);
            }
            final CompactionAgent agent = new CompactionAgent(source, new RateLimiter(0));
            while (!source.isCompactionComplete()) {
                if (agent.doWork() == 0) {
                    break;
                }
            }

            // A full transfer after compaction must still converge the replica: records now
            // live in compaction files whose max sequence is tracked for skipping.
            source.replayFrom(1, applyTo(replica));
            assertEquals(oracle.size(), replica.size(), "replica live count after compaction");
            for (final Map.Entry<Integer, byte[]> e : oracle.entrySet()) {
                assertArrayEquals(e.getValue(), replica.get(key(e.getKey())), "key " + e.getKey());
            }
        }
    }
}
