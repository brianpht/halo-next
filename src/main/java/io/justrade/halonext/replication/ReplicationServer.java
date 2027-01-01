/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.replication;

import io.justrade.halonext.api.HaloDB;
import io.justrade.halonext.api.HaloDBException;
import io.justrade.halonext.core.ChangeConsumer;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Serves replication change deltas from a source {@link HaloDB} to remote followers over
 * TCP (ADR-0014). A follower handshakes, then requests the head sequence or a replay range;
 * the server streams the incremental delta (reusing the record / tombstone flyweights as
 * the wire payload) and ends each range with the current head. Single-writer and the
 * source's hot path are untouched - serving only calls the existing cold-path
 * {@code replayFrom}.
 *
 * <p>Threading is blocking thread-per-connection (followers are few, and {@code replayFrom}
 * is a blocking, compaction-pausing scan that would stall a shared event loop). Handler
 * threads are daemons. Close the server before the source database.
 */
public final class ReplicationServer implements AutoCloseable {

    /** Default idle read timeout after which a silent connection is dropped. */
    public static final int DEFAULT_SO_TIMEOUT_MS = 30_000;

    private final HaloDB source;
    private final ReplicationAuthenticator authenticator;
    private final int soTimeoutMs;
    private final ServerSocket serverSocket;
    private final Set<Socket> connections = Collections.synchronizedSet(new HashSet<>());
    private final Thread acceptThread;
    private volatile boolean running;

    /** Opens a server bound to {@code port} (0 for an ephemeral port), accepting all connections. */
    public ReplicationServer(final HaloDB source, final int port) throws IOException {
        this(source, port, ReplicationAuthenticator.ACCEPT_ALL, DEFAULT_SO_TIMEOUT_MS);
    }

    /** Opens a server bound to {@code port} (0 for an ephemeral port) with the given authenticator. */
    public ReplicationServer(final HaloDB source, final int port, final ReplicationAuthenticator authenticator)
            throws IOException {
        this(source, port, authenticator, DEFAULT_SO_TIMEOUT_MS);
    }

    /** Opens a server with an explicit idle read timeout (0 for none); a silent connection is dropped after it. */
    public ReplicationServer(
            final HaloDB source, final int port, final ReplicationAuthenticator authenticator, final int soTimeoutMs)
            throws IOException {
        this.source = source;
        this.authenticator = authenticator;
        this.soTimeoutMs = soTimeoutMs;
        this.serverSocket = new ServerSocket();
        this.serverSocket.setReuseAddress(true);
        this.serverSocket.bind(new InetSocketAddress(port));
        this.acceptThread = new Thread(this::acceptLoop, "halo-replication-accept");
        this.acceptThread.setDaemon(true);
    }

    /** Starts accepting connections. Idempotent-safe to call once. */
    public void start() {
        running = true;
        acceptThread.start();
    }

    /** The bound port (useful when constructed with port 0). */
    public int port() {
        return serverSocket.getLocalPort();
    }

    private void acceptLoop() {
        while (running) {
            final Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (final IOException e) {
                return; // server closed
            }
            connections.add(socket);
            final Thread handler = new Thread(() -> handle(socket), "halo-replication-handler");
            handler.setDaemon(true);
            handler.start();
        }
    }

    private void handle(final Socket socket) {
        final WireCodec codec = new WireCodec();
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(soTimeoutMs);
        } catch (final IOException e) {
            connections.remove(socket);
            return;
        }
        try (socket;
                DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()))) {
            if (!handshake(in, out)) {
                return;
            }
            serve(codec, in, out);
        } catch (final EOFException eof) {
            // Client closed the connection; normal.
        } catch (final IOException | HaloDBException e) {
            // Connection error; drop it.
        } finally {
            connections.remove(socket);
        }
    }

    private boolean handshake(final DataInputStream in, final DataOutputStream out) throws IOException {
        final int type = in.readByte() & 0xFF;
        if (type != ReplicationProtocol.MSG_HELLO) {
            sendError(out, ReplicationProtocol.ERROR_VERSION_MISMATCH);
            return false;
        }
        final int clientVersion = in.readInt();
        final int tokenLen = in.readInt();
        if (tokenLen < 0 || tokenLen > ReplicationProtocol.MAX_FRAME) {
            return false;
        }
        final byte[] token = new byte[tokenLen];
        in.readFully(token);
        if (clientVersion != ReplicationProtocol.PROTOCOL_VERSION) {
            sendError(out, ReplicationProtocol.ERROR_VERSION_MISMATCH);
            return false;
        }
        if (!authenticator.authenticate(token)) {
            sendError(out, ReplicationProtocol.ERROR_UNAUTHENTICATED);
            return false;
        }
        out.writeByte(ReplicationProtocol.MSG_HELLO_ACK);
        out.writeInt(ReplicationProtocol.PROTOCOL_VERSION);
        out.writeLong(source.epoch());
        out.flush();
        return true;
    }

    private void serve(final WireCodec codec, final DataInputStream in, final DataOutputStream out)
            throws IOException, HaloDBException {
        while (running) {
            final int type = in.readByte() & 0xFF;
            switch (type) {
                case ReplicationProtocol.MSG_HEAD_REQUEST -> {
                    out.writeByte(ReplicationProtocol.MSG_HEAD);
                    out.writeLong(source.headSequenceNumber());
                    out.flush();
                }
                case ReplicationProtocol.MSG_REPLAY_REQUEST -> {
                    final long fromSequence = in.readLong();
                    final ChangeConsumer wire = new ChangeConsumer() {
                        @Override
                        public void onPut(final byte[] key, final byte[] value, final long seq) throws IOException {
                            codec.writePut(out, key, value, seq);
                        }

                        @Override
                        public void onDelete(final byte[] key, final long seq) throws IOException {
                            codec.writeDelete(out, key, seq);
                        }
                    };
                    final long head = source.replayFrom(fromSequence, wire);
                    out.writeByte(ReplicationProtocol.MSG_END);
                    out.writeLong(head);
                    out.flush();
                }
                case ReplicationProtocol.MSG_KEEPALIVE -> {
                    // Liveness ping; nothing to send back, the read itself refreshed the deadline.
                }
                default -> throw new IOException("unexpected message type: " + type);
            }
        }
    }

    private static void sendError(final DataOutputStream out, final int code) throws IOException {
        out.writeByte(ReplicationProtocol.MSG_ERROR);
        out.writeInt(code);
        out.flush();
    }

    @Override
    public void close() {
        running = false;
        try {
            serverSocket.close();
        } catch (final IOException ignored) {
            // best effort
        }
        synchronized (connections) {
            for (final Socket socket : connections) {
                try {
                    socket.close();
                } catch (final IOException ignored) {
                    // best effort
                }
            }
        }
    }
}
