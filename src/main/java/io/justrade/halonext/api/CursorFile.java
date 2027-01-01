/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.api;

import io.justrade.halonext.buffer.Checksums;
import io.justrade.halonext.buffer.Format;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * A tiny, CRC32C-checked file that persists a follower's replication cursor (the
 * last source sequence number it has applied). Written atomically via a temp file
 * plus rename so a crash mid-write never leaves a torn cursor: the previous valid
 * cursor survives, and a missing or corrupt file reads back as {@code 0} (resume
 * from a full transfer). Because delivery is idempotent, re-applying the range
 * after the last durable cursor is always safe.
 *
 * <p>Layout (16 bytes, little-endian): {@code crc32c(0,4)} over bytes [4, 16),
 * {@code version(4,1)}, {@code reserved(5,3)}, {@code cursor(8,8)}.
 */
final class CursorFile {

    static final int VERSION = 1;
    static final int LENGTH = 16;

    private static final int VERSION_OFFSET = Format.CHECKSUM_SIZE;
    private static final int CURSOR_OFFSET = 8;
    private static final int CHECKSUM_REGION_LENGTH = LENGTH - Format.CHECKSUM_SIZE;
    private static final String TEMP_SUFFIX = ".tmp";

    private CursorFile() {}

    /** Reads the persisted cursor, or {@code 0} when the file is missing or corrupt. */
    static long read(final Path path) throws IOException {
        if (!Files.exists(path)) {
            return 0L;
        }
        final ByteBuffer bb = ByteBuffer.allocateDirect(LENGTH);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            while (bb.hasRemaining()) {
                if (channel.read(bb) < 0) {
                    break;
                }
            }
        }
        if (bb.position() < LENGTH) {
            return 0L;
        }
        final UnsafeBuffer buffer = new UnsafeBuffer(bb);
        final long stored = buffer.getInt(0, Format.BYTE_ORDER) & 0xFFFF_FFFFL;
        final long computed = Checksums.crc32c(buffer, Format.CHECKSUM_SIZE, CHECKSUM_REGION_LENGTH);
        if (stored != computed || (buffer.getByte(VERSION_OFFSET) & 0xFF) != VERSION) {
            return 0L;
        }
        return buffer.getLong(CURSOR_OFFSET, Format.BYTE_ORDER);
    }

    /** Atomically writes {@code cursor} to {@code path} (temp file, force, rename). */
    static void write(final Path path, final long cursor) throws IOException {
        final ByteBuffer bb = ByteBuffer.allocateDirect(LENGTH);
        final UnsafeBuffer buffer = new UnsafeBuffer(bb);
        buffer.putByte(VERSION_OFFSET, (byte) VERSION);
        buffer.putLong(CURSOR_OFFSET, cursor, Format.BYTE_ORDER);
        final long crc = Checksums.crc32c(buffer, Format.CHECKSUM_SIZE, CHECKSUM_REGION_LENGTH);
        buffer.putInt(0, (int) crc, Format.BYTE_ORDER);
        bb.clear().limit(LENGTH);

        final Path tmp = path.resolveSibling(path.getFileName() + TEMP_SUFFIX);
        try (FileChannel channel = FileChannel.open(
                tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            while (bb.hasRemaining()) {
                channel.write(bb);
            }
            channel.force(true);
        }
        try {
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException ex) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
