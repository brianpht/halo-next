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
import io.justrade.halonext.core.ChangeConsumer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FollowerIT {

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
                .setNumberOfRecords(2048)
                .setCompactionEnabled(false);
    }

    private static void assertConverged(final HaloDB replica, final Map<Integer, byte[]> oracle) throws Exception {
        assertEquals(oracle.size(), replica.size(), "replica live count");
        for (final Map.Entry<Integer, byte[]> e : oracle.entrySet()) {
            assertArrayEquals(e.getValue(), replica.get(key(e.getKey())), "key " + e.getKey());
        }
    }

    @Test
    void followerCatchesUpIncrementallyAndPersistsCursor(
            @TempDir final Path aDir, @TempDir final Path bDir, @TempDir final Path cursorDir) throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        final Path cursorFile = cursorDir.resolve("replica.cursor");
        try (HaloDB source = HaloDB.open(aDir, options());
                HaloDB replica = HaloDB.open(bDir, options())) {

            for (int i = 0; i < 40; i++) {
                final byte[] v = value(i, 0);
                source.put(key(i), v);
                oracle.put(i, v);
            }

            final Follower follower = new Follower(replica, cursorFile);
            assertEquals(0L, follower.cursor(), "fresh follower starts at zero");
            final long head1 = follower.apply(source);
            assertConverged(replica, oracle);
            assertEquals(head1, follower.cursor(), "cursor advanced to source head");
            assertTrue(head1 > 0, "head reflects assigned sequences");

            // More changes: new keys, overwrites, a delete.
            for (int i = 40; i < 60; i++) {
                final byte[] v = value(i, 0);
                source.put(key(i), v);
                oracle.put(i, v);
            }
            for (int i = 0; i < 10; i++) {
                final byte[] v = value(i, 2);
                source.put(key(i), v);
                oracle.put(i, v);
            }
            source.delete(key(39));
            oracle.remove(39);

            final long head2 = follower.apply(source);
            assertConverged(replica, oracle);
            assertNull(replica.get(key(39)));
            assertTrue(head2 > head1, "cursor advances on the second apply");
            assertEquals(head2, CursorFile.read(cursorFile), "cursor persisted to disk");
        }
    }

    @Test
    void cursorSurvivesFollowerRestart(
            @TempDir final Path aDir, @TempDir final Path bDir, @TempDir final Path cursorDir) throws Exception {
        final Path cursorFile = cursorDir.resolve("replica.cursor");
        try (HaloDB source = HaloDB.open(aDir, options());
                HaloDB replica = HaloDB.open(bDir, options())) {

            for (int i = 0; i < 20; i++) {
                source.put(key(i), value(i, 0));
            }
            final long head = new Follower(replica, cursorFile).apply(source);

            // A brand new follower (simulating a restart) resumes from the persisted cursor.
            final Follower restarted = new Follower(replica, cursorFile);
            assertEquals(head, restarted.cursor(), "restart resumes from the persisted cursor");

            // With no new source changes, applying again is a no-op that does not regress.
            assertEquals(head, restarted.apply(source));
        }
    }

    @Test
    void crashMidApplyConvergesWithoutDivergence(
            @TempDir final Path aDir, @TempDir final Path bDir, @TempDir final Path cursorDir) throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        final Path cursorFile = cursorDir.resolve("replica.cursor");
        try (HaloDB source = HaloDB.open(aDir, options());
                HaloDB replica = HaloDB.open(bDir, options())) {

            for (int i = 0; i < 30; i++) {
                final byte[] v = value(i, 0);
                source.put(key(i), v);
                oracle.put(i, v);
            }
            source.delete(key(5));
            oracle.remove(5);

            // Simulate a crash: the delta is applied to the replica but the process dies
            // before the cursor is persisted (the cursor file is never written).
            source.replayFrom(1, new ChangeConsumer() {
                @Override
                public void onPut(final byte[] k, final byte[] v, final long seq) throws IOException {
                    try {
                        replica.put(k, v);
                    } catch (final HaloDBException ex) {
                        throw new IOException(ex);
                    }
                }

                @Override
                public void onDelete(final byte[] k, final long seq) throws IOException {
                    try {
                        replica.delete(k);
                    } catch (final HaloDBException ex) {
                        throw new IOException(ex);
                    }
                }
            });
            assertEquals(0L, CursorFile.read(cursorFile), "cursor was not persisted before the crash");

            // After restart the follower re-applies the overlapping range from zero.
            // Idempotent delivery must converge the replica without duplicates.
            final Follower follower = new Follower(replica, cursorFile);
            assertEquals(0L, follower.cursor());
            follower.apply(source);
            assertConverged(replica, oracle);
            assertNull(replica.get(key(5)));
        }
    }

    @Test
    void replicateToConvenienceKeepsReplicaCaughtUp(
            @TempDir final Path aDir, @TempDir final Path bDir, @TempDir final Path cursorDir) throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        final Path cursorFile = cursorDir.resolve("replica.cursor");
        try (HaloDB source = HaloDB.open(aDir, options());
                HaloDB replica = HaloDB.open(bDir, options())) {

            for (int round = 0; round < 3; round++) {
                for (int i = round * 10; i < round * 10 + 10; i++) {
                    final byte[] v = value(i, round);
                    source.put(key(i), v);
                    oracle.put(i, v);
                }
                final long head = source.replicateTo(replica, cursorFile);
                assertConverged(replica, oracle);
                assertEquals(head, CursorFile.read(cursorFile), "convenience method persists the cursor");
            }

            assertTrue(Files.exists(cursorFile));
        }
    }
}
