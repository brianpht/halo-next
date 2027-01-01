/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.replication;

/**
 * Wire protocol constants for cross-process replication (ADR-0014). A message is a
 * one-byte type followed by type-specific fields; data events carry the existing
 * record / tombstone flyweight bytes (with their CRC32C) as an opaque, length-prefixed
 * payload. The control fields use {@code DataInput} / {@code DataOutput} (big-endian)
 * framing; the flyweight payloads keep their own little-endian layout.
 */
final class ReplicationProtocol {

    static final int PROTOCOL_VERSION = 1;

    static final int MSG_HELLO = 1;
    static final int MSG_HELLO_ACK = 2;
    static final int MSG_HEAD_REQUEST = 3;
    static final int MSG_HEAD = 4;
    static final int MSG_REPLAY_REQUEST = 5;
    static final int MSG_PUT = 6;
    static final int MSG_DELETE = 7;
    static final int MSG_END = 8;
    static final int MSG_ERROR = 9;
    static final int MSG_KEEPALIVE = 10;

    static final int ERROR_VERSION_MISMATCH = 1;
    static final int ERROR_UNAUTHENTICATED = 2;
    static final int ERROR_INTERNAL = 3;

    /** Initial codec scratch capacity; grows to fit a larger record. */
    static final int INITIAL_BUFFER = 64 * 1024;

    /** Hard cap on a single frame payload to reject a corrupt or hostile length. */
    static final int MAX_FRAME = 256 * 1024 * 1024;

    private ReplicationProtocol() {}
}
