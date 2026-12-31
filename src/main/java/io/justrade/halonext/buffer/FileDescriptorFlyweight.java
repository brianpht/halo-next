/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.buffer;

import static io.justrade.halonext.buffer.Format.BYTE_ORDER;
import static io.justrade.halonext.buffer.Format.CHECKSUM_SIZE;

import org.agrona.MutableDirectBuffer;

/**
 * Zero-copy flyweight for a single catalog file descriptor (halo-next Format v1).
 * Each descriptor chronicles one data file: its liveness state, id, total bytes,
 * and stale bytes. Descriptors are fixed size and addressed by slot within the
 * catalog file; see {@code io.justrade.halonext.core.Catalog}.
 *
 * <p>Layout (26 bytes, little-endian):
 *
 * <pre>
 *   crc32c(0,4) version(4,1) state(5,1) fileId(6,4) totalBytes(10,8)
 *   staleBytes(18,8)
 * </pre>
 *
 * <p>{@code state} is {@code 0} for a free slot and {@code 1} for a live data
 * file. The CRC32C covers every byte after the checksum field, so a torn or
 * stale slot write is detected and ignored on read.
 */
public final class FileDescriptorFlyweight {

    /** Free (unused) slot. */
    public static final int STATE_FREE = 0;

    /** Slot describes a live data file. */
    public static final int STATE_LIVE = 1;

    public static final int CHECKSUM_OFFSET = 0;
    public static final int VERSION_OFFSET = 4;
    public static final int STATE_OFFSET = 5;
    public static final int FILE_ID_OFFSET = 6;
    public static final int TOTAL_BYTES_OFFSET = 10;
    public static final int STALE_BYTES_OFFSET = 18;
    public static final int LENGTH = 26;

    private MutableDirectBuffer buffer;
    private int offset;

    public FileDescriptorFlyweight wrap(final MutableDirectBuffer buffer, final int offset) {
        this.buffer = buffer;
        this.offset = offset;
        return this;
    }

    public int version() {
        return buffer.getByte(offset + VERSION_OFFSET) & 0xFF;
    }

    public FileDescriptorFlyweight version(final int version) {
        buffer.putByte(offset + VERSION_OFFSET, (byte) version);
        return this;
    }

    public int state() {
        return buffer.getByte(offset + STATE_OFFSET) & 0xFF;
    }

    public FileDescriptorFlyweight state(final int state) {
        buffer.putByte(offset + STATE_OFFSET, (byte) state);
        return this;
    }

    public int fileId() {
        return buffer.getInt(offset + FILE_ID_OFFSET, BYTE_ORDER);
    }

    public FileDescriptorFlyweight fileId(final int fileId) {
        buffer.putInt(offset + FILE_ID_OFFSET, fileId, BYTE_ORDER);
        return this;
    }

    public long totalBytes() {
        return buffer.getLong(offset + TOTAL_BYTES_OFFSET, BYTE_ORDER);
    }

    public FileDescriptorFlyweight totalBytes(final long totalBytes) {
        buffer.putLong(offset + TOTAL_BYTES_OFFSET, totalBytes, BYTE_ORDER);
        return this;
    }

    public long staleBytes() {
        return buffer.getLong(offset + STALE_BYTES_OFFSET, BYTE_ORDER);
    }

    public FileDescriptorFlyweight staleBytes(final long staleBytes) {
        buffer.putLong(offset + STALE_BYTES_OFFSET, staleBytes, BYTE_ORDER);
        return this;
    }

    public long checksum() {
        return buffer.getInt(offset + CHECKSUM_OFFSET, BYTE_ORDER) & 0xFFFF_FFFFL;
    }

    /** Computes the CRC32C over every byte after the checksum field. */
    public long computeChecksum() {
        return Checksums.crc32c(buffer, offset + CHECKSUM_SIZE, LENGTH - CHECKSUM_SIZE);
    }

    /** Computes and writes the checksum. Call after all other fields are set. */
    public FileDescriptorFlyweight storeChecksum() {
        buffer.putInt(offset + CHECKSUM_OFFSET, (int) computeChecksum(), BYTE_ORDER);
        return this;
    }

    public boolean verifyChecksum() {
        return computeChecksum() == checksum();
    }
}
