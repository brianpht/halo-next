/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.replication;

import io.justrade.halonext.buffer.Format;
import io.justrade.halonext.buffer.RecordFlyweight;
import io.justrade.halonext.buffer.TombstoneFlyweight;
import io.justrade.halonext.core.ChangeConsumer;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.agrona.BitUtil;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Encodes and decodes replication data events on the wire, reusing the on-disk
 * {@link RecordFlyweight} and {@link TombstoneFlyweight} (with their CRC32C) as the
 * length-prefixed payload of a {@code PUT} / {@code DELETE} message (ADR-0014). One codec
 * instance is owned by a single connection thread; its direct scratch buffer grows to fit
 * the largest record seen and is never shared across threads.
 */
final class WireCodec {

    private final RecordFlyweight record = new RecordFlyweight();
    private final TombstoneFlyweight tombstone = new TombstoneFlyweight();
    private UnsafeBuffer scratch;
    private byte[] staging;

    WireCodec() {
        allocate(ReplicationProtocol.INITIAL_BUFFER);
    }

    private void allocate(final int capacity) {
        this.scratch = new UnsafeBuffer(ByteBuffer.allocateDirect(capacity));
        this.staging = new byte[capacity];
    }

    private void ensureCapacity(final int needed) {
        if (needed > ReplicationProtocol.MAX_FRAME) {
            throw new IllegalArgumentException("frame too large: " + needed);
        }
        if (needed > scratch.capacity()) {
            allocate(BitUtil.findNextPositivePowerOfTwo(needed));
        }
    }

    /** Writes a {@code PUT} message: the record flyweight bytes, length-prefixed. */
    void writePut(final DataOutputStream out, final byte[] key, final byte[] value, final long sequenceNumber)
            throws IOException {
        final int length = RecordFlyweight.HEADER_LENGTH + key.length + value.length;
        ensureCapacity(length);
        record.wrap(scratch, 0)
                .version(Format.DATA_FILE_VERSION)
                .keySize(key.length)
                .valueSize(value.length)
                .sequenceNumber(sequenceNumber);
        scratch.putBytes(record.keyOffset(), key);
        scratch.putBytes(record.valueOffset(), value);
        record.storeChecksum();
        out.writeByte(ReplicationProtocol.MSG_PUT);
        out.writeInt(length);
        scratch.getBytes(0, staging, 0, length);
        out.write(staging, 0, length);
    }

    /** Writes a {@code DELETE} message: the tombstone flyweight bytes, length-prefixed. */
    void writeDelete(final DataOutputStream out, final byte[] key, final long sequenceNumber) throws IOException {
        final int length = TombstoneFlyweight.HEADER_LENGTH + key.length;
        ensureCapacity(length);
        tombstone
                .wrap(scratch, 0)
                .version(Format.TOMBSTONE_FILE_VERSION)
                .sequenceNumber(sequenceNumber)
                .keySize(key.length);
        scratch.putBytes(tombstone.keyOffset(), key);
        tombstone.storeChecksum();
        out.writeByte(ReplicationProtocol.MSG_DELETE);
        out.writeInt(length);
        scratch.getBytes(0, staging, 0, length);
        out.write(staging, 0, length);
    }

    /** Reads a {@code PUT} payload (the type byte already consumed) and delivers it to {@code consumer}. */
    void readPut(final DataInputStream in, final ChangeConsumer consumer) throws IOException {
        final int length = readFrameInto(in);
        record.wrap(scratch, 0);
        if (length < RecordFlyweight.HEADER_LENGTH || record.recordLength() != length || !record.verifyChecksum()) {
            throw new IOException("corrupt PUT frame");
        }
        final byte[] key = new byte[record.keySize()];
        scratch.getBytes(record.keyOffset(), key);
        final byte[] value = new byte[record.valueSize()];
        scratch.getBytes(record.valueOffset(), value);
        consumer.onPut(key, value, record.sequenceNumber());
    }

    /** Reads a {@code DELETE} payload (the type byte already consumed) and delivers it to {@code consumer}. */
    void readDelete(final DataInputStream in, final ChangeConsumer consumer) throws IOException {
        final int length = readFrameInto(in);
        tombstone.wrap(scratch, 0);
        if (length < TombstoneFlyweight.HEADER_LENGTH
                || tombstone.entryLength() != length
                || !tombstone.verifyChecksum()) {
            throw new IOException("corrupt DELETE frame");
        }
        final byte[] key = new byte[tombstone.keySize()];
        scratch.getBytes(tombstone.keyOffset(), key);
        consumer.onDelete(key, tombstone.sequenceNumber());
    }

    private int readFrameInto(final DataInputStream in) throws IOException {
        final int length = in.readInt();
        if (length < 0 || length > ReplicationProtocol.MAX_FRAME) {
            throw new IOException("bad frame length: " + length);
        }
        ensureCapacity(length);
        in.readFully(staging, 0, length);
        scratch.putBytes(0, staging, 0, length);
        return length;
    }
}
