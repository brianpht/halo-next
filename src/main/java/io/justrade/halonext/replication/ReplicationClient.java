/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.replication;

import io.justrade.halonext.api.ChangeSource;
import io.justrade.halonext.api.HaloDBException;
import io.justrade.halonext.core.ChangeConsumer;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * A remote replication source: a {@link ChangeSource} that reaches a
 * {@link ReplicationServer} over TCP (ADR-0014), so a {@code Follower} or
 * {@code ReplayMerge} drives a cross-process replica exactly like a local one. The
 * client holds one connection and reconnects transparently: any connection error drops
 * the socket and the next call re-handshakes, so an idempotent follower loop recovers on
 * its own. Not thread-safe; drive it from a single thread (for example one
 * {@code ReplayMerge} loop).
 */
public final class ReplicationClient implements ChangeSource, AutoCloseable {

    private final String host;
    private final int port;
    private final byte[] token;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final WireCodec codec = new WireCodec();

    private Socket socket;
    private DataInputStream in;
    private DataOutputStream out;
    private boolean connected;
    private long sourceEpoch;

    /** Connects lazily to {@code host:port} with no auth token, a 10s connect timeout, and no read timeout. */
    public ReplicationClient(final String host, final int port) {
        this(host, port, new byte[0], 10_000, 0);
    }

    /** Connects lazily to {@code host:port}, presenting {@code token} and using {@code connectTimeoutMs}. */
    public ReplicationClient(final String host, final int port, final byte[] token, final int connectTimeoutMs) {
        this(host, port, token, connectTimeoutMs, 0);
    }

    /**
     * Connects lazily to {@code host:port}.
     *
     * @param readTimeoutMs socket read timeout in milliseconds (0 for none); a stalled server
     *     beyond this drops the connection so the next call reconnects.
     */
    public ReplicationClient(
            final String host,
            final int port,
            final byte[] token,
            final int connectTimeoutMs,
            final int readTimeoutMs) {
        this.host = host;
        this.port = port;
        this.token = token.clone();
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
    }

    /** The source epoch (generation, ADR-0015) observed in the last handshake; 0 before the first connect. */
    public long sourceEpoch() {
        return sourceEpoch;
    }

    @Override
    public long headSequenceNumber() throws HaloDBException {
        try {
            ensureConnected();
            out.writeByte(ReplicationProtocol.MSG_HEAD_REQUEST);
            out.flush();
            final int type = in.readByte() & 0xFF;
            if (type != ReplicationProtocol.MSG_HEAD) {
                throw new IOException("unexpected reply to HEAD_REQUEST: " + type);
            }
            return in.readLong();
        } catch (final IOException e) {
            disconnect();
            throw new HaloDBException("replication head request failed", e);
        }
    }

    @Override
    public long replayFrom(final long fromSequence, final ChangeConsumer consumer) throws HaloDBException {
        try {
            ensureConnected();
            out.writeByte(ReplicationProtocol.MSG_REPLAY_REQUEST);
            out.writeLong(fromSequence);
            out.flush();
            while (true) {
                final int type = in.readByte() & 0xFF;
                switch (type) {
                    case ReplicationProtocol.MSG_PUT -> codec.readPut(in, consumer);
                    case ReplicationProtocol.MSG_DELETE -> codec.readDelete(in, consumer);
                    case ReplicationProtocol.MSG_END -> {
                        return in.readLong();
                    }
                    default -> throw new IOException("unexpected replay message: " + type);
                }
            }
        } catch (final IOException e) {
            disconnect();
            throw new HaloDBException("replication replay failed", e);
        }
    }

    private void ensureConnected() throws IOException {
        if (connected) {
            return;
        }
        final Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
        s.setTcpNoDelay(true);
        if (readTimeoutMs > 0) {
            s.setSoTimeout(readTimeoutMs);
        }
        this.socket = s;
        this.in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
        this.out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
        this.sourceEpoch = handshake();
        this.connected = true;
    }

    private long handshake() throws IOException {
        out.writeByte(ReplicationProtocol.MSG_HELLO);
        out.writeInt(ReplicationProtocol.PROTOCOL_VERSION);
        out.writeInt(token.length);
        out.write(token);
        out.flush();
        final int type = in.readByte() & 0xFF;
        if (type == ReplicationProtocol.MSG_ERROR) {
            throw new IOException("handshake rejected, code " + in.readInt());
        }
        if (type != ReplicationProtocol.MSG_HELLO_ACK) {
            throw new IOException("unexpected handshake reply: " + type);
        }
        final int serverVersion = in.readInt();
        if (serverVersion != ReplicationProtocol.PROTOCOL_VERSION) {
            throw new IOException("protocol version mismatch: " + serverVersion);
        }
        return in.readLong();
    }

    private void disconnect() {
        connected = false;
        if (socket != null) {
            try {
                socket.close();
            } catch (final IOException ignored) {
                // best effort
            }
            socket = null;
        }
    }

    @Override
    public void close() {
        disconnect();
    }
}
