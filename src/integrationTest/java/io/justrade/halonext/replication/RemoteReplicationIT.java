/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.replication;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.justrade.halonext.api.Follower;
import io.justrade.halonext.api.HaloDB;
import io.justrade.halonext.api.ReplayMerge;
import io.justrade.halonext.config.HaloDBOptions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RemoteReplicationIT {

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

    private static void assertConverged(final HaloDB replica, final Map<Integer, byte[]> oracle) throws Exception {
        assertEquals(oracle.size(), replica.size(), "replica live count");
        for (final Map.Entry<Integer, byte[]> e : oracle.entrySet()) {
            assertArrayEquals(e.getValue(), replica.get(key(e.getKey())), "key " + e.getKey());
        }
    }

    @Test
    void fullTransferAndIncrementalOverWire(
            @TempDir final Path aDir, @TempDir final Path bDir, @TempDir final Path cursorDir) throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        final Path cursorFile = cursorDir.resolve("replica.cursor");
        try (HaloDB source = HaloDB.open(aDir, options());
                HaloDB replica = HaloDB.open(bDir, options());
                ReplicationServer server = new ReplicationServer(source, 0)) {
            server.start();
            try (ReplicationClient client = new ReplicationClient("localhost", server.port())) {
                final Follower follower = new Follower(replica, cursorFile);

                for (int i = 0; i < 120; i++) {
                    final byte[] v = value(i, 0);
                    source.put(key(i), v);
                    oracle.put(i, v);
                }
                follower.apply(client);
                assertConverged(replica, oracle);

                // Incremental: overwrites, new keys, a delete, applied over the same connection.
                for (int i = 0; i < 20; i++) {
                    final byte[] v = value(i, 1);
                    source.put(key(i), v);
                    oracle.put(i, v);
                }
                for (int i = 120; i < 150; i++) {
                    final byte[] v = value(i, 0);
                    source.put(key(i), v);
                    oracle.put(i, v);
                }
                source.delete(key(99));
                oracle.remove(99);

                follower.apply(client);
                assertConverged(replica, oracle);
                assertNull(replica.get(key(99)), "delete propagates over the wire");
            }
        }
    }

    @Test
    void backgroundReplayMergeConvergesOverWire(
            @TempDir final Path aDir, @TempDir final Path bDir, @TempDir final Path cursorDir) throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        try (HaloDB source = HaloDB.open(aDir, options());
                HaloDB replica = HaloDB.open(bDir, options());
                ReplicationServer server = new ReplicationServer(source, 0)) {
            server.start();
            try (ReplicationClient client = new ReplicationClient("localhost", server.port());
                    ReplayMerge merge = new ReplayMerge(client, replica, cursorDir.resolve("replica.cursor"), 2)) {
                merge.start();

                for (int round = 0; round < 6; round++) {
                    for (int i = 0; i < 30; i++) {
                        final int k = round * 30 + i;
                        final byte[] v = value(k, round);
                        source.put(key(k), v);
                        oracle.put(k, v);
                    }
                    if (round > 0) {
                        source.delete(key(round));
                        oracle.remove(round);
                    }
                    Thread.sleep(10);
                }

                final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
                while (System.currentTimeMillis() < deadline && merge.cursor() < source.headSequenceNumber()) {
                    Thread.sleep(5);
                }
                assertTrue(merge.cursor() >= source.headSequenceNumber(), "follower caught up over the wire");
                assertConverged(replica, oracle);
            }
        }
    }
}
