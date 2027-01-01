/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.justrade.halonext.config.HaloDBOptions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReplayMergeIT {

    private static final long TIMEOUT_MS = 20_000;

    private static byte[] key(final int i) {
        return ("key-" + i).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] value(final int i, final int round) {
        return ("value-" + i + "-r" + round + "-payload").getBytes(StandardCharsets.UTF_8);
    }

    private static HaloDBOptions options() {
        return new HaloDBOptions()
                .setMaxFileSize(256)
                .setMaxTombstoneFileSize(128)
                .setNumberOfRecords(8192)
                .setCompactionEnabled(false);
    }

    private static void awaitCaughtUp(final HaloDB source, final ReplayMerge merge) throws Exception {
        final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            assertNull(merge.error(), "follower loop error");
            if (merge.cursor() >= source.headSequenceNumber()) {
                return;
            }
            Thread.sleep(5);
        }
        throw new AssertionError(
                "follower did not catch up: cursor=" + merge.cursor() + " head=" + source.headSequenceNumber());
    }

    private static void assertConverged(final HaloDB replica, final Map<Integer, byte[]> oracle) throws Exception {
        assertEquals(oracle.size(), replica.size(), "replica live count");
        for (final Map.Entry<Integer, byte[]> e : oracle.entrySet()) {
            assertArrayEquals(e.getValue(), replica.get(key(e.getKey())), "key " + e.getKey());
        }
    }

    @Test
    void catchesUpFromBacklogAndConverges(
            @TempDir final Path aDir, @TempDir final Path bDir, @TempDir final Path cursorDir) throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        try (HaloDB source = HaloDB.open(aDir, options());
                HaloDB replica = HaloDB.open(bDir, options())) {

            for (int i = 0; i < 300; i++) {
                final byte[] v = value(i, 0);
                source.put(key(i), v);
                oracle.put(i, v);
            }

            try (ReplayMerge merge = new ReplayMerge(source, replica, cursorDir.resolve("replica.cursor"), 2)) {
                merge.start();
                awaitCaughtUp(source, merge);
                assertConverged(replica, oracle);
                assertTrue(merge.isCaughtUp());
                assertEquals(0, merge.lag());
            }
        }
    }

    @Test
    void followsContinuousWritesAndConvergesOnQuiesce(
            @TempDir final Path aDir, @TempDir final Path bDir, @TempDir final Path cursorDir) throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        try (HaloDB source = HaloDB.open(aDir, options());
                HaloDB replica = HaloDB.open(bDir, options());
                ReplayMerge merge = new ReplayMerge(source, replica, cursorDir.resolve("replica.cursor"), 1)) {

            merge.start();

            // A live stream: new keys, overwrites, and a few deletes interleaved over time.
            for (int round = 0; round < 6; round++) {
                for (int i = 0; i < 40; i++) {
                    final int k = round * 40 + i;
                    final byte[] v = value(k, round);
                    source.put(key(k), v);
                    oracle.put(k, v);
                }
                // Overwrite and delete some already-rolled keys.
                if (round > 0) {
                    final int ow = round * 7;
                    final byte[] v = value(ow, 99);
                    source.put(key(ow), v);
                    oracle.put(ow, v);
                    source.delete(key(round));
                    oracle.remove(round);
                }
                Thread.sleep(10);
            }

            // On quiesce the follower must converge to the source's live state.
            awaitCaughtUp(source, merge);
            assertConverged(replica, oracle);
            assertTrue(merge.isCaughtUp(), "caught up after quiesce");
            assertEquals(0, merge.lag(), "zero lag after quiesce");
            assertNull(replica.get(key(5)), "a deleted key stays absent on the replica");
        }
    }

    @Test
    void resumesFromPersistedCursorAfterLoopRestart(
            @TempDir final Path aDir, @TempDir final Path bDir, @TempDir final Path cursorDir) throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        final Path cursorFile = cursorDir.resolve("replica.cursor");
        try (HaloDB source = HaloDB.open(aDir, options());
                HaloDB replica = HaloDB.open(bDir, options())) {

            for (int i = 0; i < 100; i++) {
                final byte[] v = value(i, 0);
                source.put(key(i), v);
                oracle.put(i, v);
            }
            final long firstCursor;
            try (ReplayMerge merge = new ReplayMerge(source, replica, cursorFile, 2)) {
                merge.start();
                awaitCaughtUp(source, merge);
                firstCursor = merge.cursor();
                assertTrue(firstCursor > 0);
            }

            // More writes while no follower is running.
            for (int i = 100; i < 160; i++) {
                final byte[] v = value(i, 0);
                source.put(key(i), v);
                oracle.put(i, v);
            }

            // A fresh merge loop must resume from the persisted cursor and converge.
            try (ReplayMerge merge = new ReplayMerge(source, replica, cursorFile, 2)) {
                assertEquals(firstCursor, merge.cursor(), "resumes from the persisted cursor");
                merge.start();
                awaitCaughtUp(source, merge);
                assertConverged(replica, oracle);
            }
        }
    }
}
