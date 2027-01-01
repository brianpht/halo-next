/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.replication;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.justrade.halonext.api.HaloDB;
import io.justrade.halonext.api.ReplayMerge;
import io.justrade.halonext.config.HaloDBOptions;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReplicationHardeningIT {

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
    void serverDropsSilentConnectionAfterTimeout(@TempDir final Path dir) throws Exception {
        try (HaloDB source = HaloDB.open(dir, options());
                ReplicationServer server = new ReplicationServer(source, 0, ReplicationAuthenticator.ACCEPT_ALL, 300)) {
            server.start();
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("localhost", server.port()), 5_000);
                socket.setSoTimeout(8_000);
                final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                final DataInputStream in = new DataInputStream(socket.getInputStream());
                out.writeByte(ReplicationProtocol.MSG_HELLO);
                out.writeInt(ReplicationProtocol.PROTOCOL_VERSION);
                out.writeInt(0);
                out.flush();
                // Handshake ack.
                assertEquals(ReplicationProtocol.MSG_HELLO_ACK, in.readByte() & 0xFF);
                in.readInt();
                in.readLong();

                // Then stay silent: the server's idle read timeout (300ms) must drop us.
                final long deadline = System.currentTimeMillis() + 5_000;
                int read = 0;
                while (System.currentTimeMillis() < deadline) {
                    read = in.read();
                    if (read < 0) {
                        break;
                    }
                }
                assertEquals(-1, read, "server closed the silent connection after its idle timeout");
            }
        }
    }

    @Test
    void clientReconnectsAfterServerRestartOnSamePort(
            @TempDir final Path aDir, @TempDir final Path bDir, @TempDir final Path cursorDir) throws Exception {
        final Map<Integer, byte[]> oracle = new HashMap<>();
        try (HaloDB source = HaloDB.open(aDir, options());
                HaloDB replica = HaloDB.open(bDir, options())) {

            final int port;
            ReplicationServer server = new ReplicationServer(source, 0);
            server.start();
            port = server.port();
            try (ReplicationClient client = new ReplicationClient("localhost", port);
                    ReplayMerge merge = new ReplayMerge(client, replica, cursorDir.resolve("replica.cursor"), 2)) {
                merge.start();

                for (int i = 0; i < 50; i++) {
                    final byte[] v = value(i, 0);
                    source.put(key(i), v);
                    oracle.put(i, v);
                }
                awaitCaughtUp(source, merge);
                assertConverged(replica, oracle);

                // Restart the server on the same port; the client must reconnect transparently.
                server.close();
                server = openOnPortWithRetry(source, port);
                server.start();

                for (int i = 50; i < 110; i++) {
                    final byte[] v = value(i, 0);
                    source.put(key(i), v);
                    oracle.put(i, v);
                }
                awaitCaughtUp(source, merge);
                assertConverged(replica, oracle);
            } finally {
                server.close();
            }
        }
    }

    private static ReplicationServer openOnPortWithRetry(final HaloDB source, final int port) throws Exception {
        // The OS may briefly hold the just-closed listening port; a restarting server retries.
        final long deadline = System.currentTimeMillis() + 5_000;
        while (true) {
            try {
                return new ReplicationServer(source, port);
            } catch (final java.net.BindException e) {
                if (System.currentTimeMillis() >= deadline) {
                    throw e;
                }
                Thread.sleep(50);
            }
        }
    }

    private static void awaitCaughtUp(final HaloDB source, final ReplayMerge merge) throws Exception {
        final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (merge.cursor() >= source.headSequenceNumber()) {
                return;
            }
            Thread.sleep(5);
        }
        assertTrue(
                merge.cursor() >= source.headSequenceNumber(),
                "follower did not catch up: cursor=" + merge.cursor() + " head=" + source.headSequenceNumber());
    }
}
