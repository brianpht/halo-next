/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.justrade.halonext.config.HaloDBOptions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChangeFeedIT {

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

    /** A change consumer that applies the delta onto a follower engine. */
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

    private static void assertConverged(final HaloEngine replica, final Map<Integer, byte[]> oracle) throws Exception {
        assertEquals(oracle.size(), replica.size(), "replica live count");
        for (final Map.Entry<Integer, byte[]> e : oracle.entrySet()) {
            assertArrayEquals(e.getValue(), replica.get(key(e.getKey())), "key " + e.getKey());
        }
    }

    @Test
    void fullTransferConvergesReplica(@TempDir final Path aDir, @TempDir final Path bDir) throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        try (HaloEngine source = HaloEngine.open(aDir, options());
                HaloEngine replica = HaloEngine.open(bDir, options())) {

            for (int i = 0; i < 80; i++) {
                final byte[] v = value(i, 0);
                source.put(key(i), v);
                oracle.put(i, v);
            }
            for (int i = 0; i < 20; i++) { // overwrite some
                final byte[] v = value(i, 1);
                source.put(key(i), v);
                oracle.put(i, v);
            }
            for (int i = 70; i < 80; i++) { // delete some
                source.delete(key(i));
                oracle.remove(i);
            }

            source.replayFrom(1, applyTo(replica));
            assertConverged(replica, oracle);
            // Deleted keys must be absent on the replica too.
            assertNull(replica.get(key(75)));
        }
    }

    @Test
    void incrementalCatchUpConverges(@TempDir final Path aDir, @TempDir final Path bDir) throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        try (HaloEngine source = HaloEngine.open(aDir, options());
                HaloEngine replica = HaloEngine.open(bDir, options())) {

            for (int i = 0; i < 40; i++) {
                final byte[] v = value(i, 0);
                source.put(key(i), v);
                oracle.put(i, v);
            }
            final long head1 = source.replayFrom(1, applyTo(replica));
            assertConverged(replica, oracle);

            // More changes after the first sync: new keys, overwrites, and a delete.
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

            final long head2 = source.replayFrom(head1 + 1, applyTo(replica));
            assertConverged(replica, oracle);
            assertNull(replica.get(key(39)));
            org.junit.jupiter.api.Assertions.assertEquals(true, head2 >= head1, "head advances");
        }
    }

    @Test
    void deleteAfterInitialSyncPropagates(@TempDir final Path aDir, @TempDir final Path bDir) throws Exception {
        try (HaloEngine source = HaloEngine.open(aDir, options());
                HaloEngine replica = HaloEngine.open(bDir, options())) {

            source.put(key(1), value(1, 0));
            final long head1 = source.replayFrom(1, applyTo(replica));
            assertArrayEquals(value(1, 0), replica.get(key(1)));

            source.delete(key(1));
            source.replayFrom(head1 + 1, applyTo(replica));
            assertNull(replica.get(key(1)), "delete should propagate to replica");
            assertEquals(0, replica.size());
        }
    }

    @Test
    void headReflectsAssignedSequences(@TempDir final Path dir) throws Exception {
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            final long emptyHead = engine.replayFrom(1, applyTo(engine));
            // Fresh engine: nothing assigned yet.
            org.junit.jupiter.api.Assertions.assertEquals(0, emptyHead);

            for (int i = 0; i < 3; i++) {
                engine.put(key(i), value(i, 0));
            }
            // Three puts assign sequences 1..3, so the head is 3. Replay into a throwaway sink.
            final long head = engine.replayFrom(Long.MAX_VALUE, new ChangeConsumer() {
                @Override
                public void onPut(final byte[] k, final byte[] v, final long seq) {}

                @Override
                public void onDelete(final byte[] k, final long seq) {}
            });
            assertEquals(3, head);
        }
    }
}
