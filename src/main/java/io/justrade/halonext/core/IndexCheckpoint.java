/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import static io.justrade.halonext.buffer.Format.BYTE_ORDER;
import static io.justrade.halonext.buffer.Format.CHECKSUM_SIZE;

import io.justrade.halonext.buffer.Checksums;
import io.justrade.halonext.buffer.Format;
import io.justrade.halonext.file.FileNames;
import io.justrade.halonext.index.IndexEntryConsumer;
import io.justrade.halonext.index.OffHeapIndex;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Serializes the off-heap index to a single, CRC-gated checkpoint file and loads it
 * back on a clean reopen, so recovery can rebuild the index from one sequential read
 * instead of replaying every index and tombstone file (see
 * docs/decisions/0011-fast-recovery.md).
 *
 * <p>The checkpoint captures only the live version of each key, so loading it needs
 * no per-key de-duplication and no tombstone pass. It is trusted only on a clean
 * shutdown; any header, chunk, or count mismatch makes {@link #load} return
 * {@code null}, and the caller falls back to the authoritative full replay.
 *
 * <p>Layout (little-endian):
 *
 * <pre>
 *   header: crc32c(0,4) version(4,1) reserved(5,3) entryCount(8,8) maxSequence(16,8)
 *   then chunks until EOF, each: payloadLen(4) crc32c(4) payload[payloadLen]
 *   payload entry: keyLen(1) fileId(4) valueOffset(4) valueSize(4) sequence(8) key[keyLen]
 * </pre>
 */
final class IndexCheckpoint {

    static final int HEADER_LENGTH = 24;
    static final int CHUNK_HEADER_LENGTH = 8;
    static final int CHUNK_PAYLOAD_CAPACITY = 1 << 16;

    private static final int VERSION_OFFSET = 4;
    private static final int ENTRY_COUNT_OFFSET = 8;
    private static final int MAX_SEQUENCE_OFFSET = 16;

    private static final int ENTRY_FIXED_LENGTH = 21;
    private static final int MAX_KEY_LENGTH = Format.MAX_KEY_SIZE;

    private IndexCheckpoint() {}

    /** Confirms a referenced data file id is open, so a checkpoint is never trusted past a missing file. */
    @FunctionalInterface
    interface FileIdValidator {
        boolean isKnownFile(int fileId);
    }

    /** Outcome of a successful load: the number of entries applied and the highest sequence seen. */
    static final class Result {
        final long entryCount;
        final long maxSequenceNumber;

        Result(final long entryCount, final long maxSequenceNumber) {
            this.entryCount = entryCount;
            this.maxSequenceNumber = maxSequenceNumber;
        }
    }

    static Path path(final Path dir) {
        return dir.resolve(FileNames.CHECKPOINT_FILE);
    }

    /** Writes a fresh checkpoint for the current index state, replacing any prior checkpoint. */
    static void write(final Path dir, final OffHeapIndex index, final long maxSequenceNumber) throws IOException {
        final Path path = path(dir);
        try (FileChannel channel = FileChannel.open(
                path,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.READ,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            final Writer writer = new Writer(channel);
            writer.reserveHeader();
            try {
                index.forEach(writer);
            } catch (final UncheckedIOException ex) {
                throw ex.getCause();
            }
            writer.finish(maxSequenceNumber);
            channel.force(true);
        } catch (final IOException | RuntimeException ex) {
            Files.deleteIfExists(path);
            throw ex;
        }
    }

    /**
     * Loads the checkpoint into {@code index}, validating every CRC and the entry count.
     * Returns {@code null} (leaving a possibly partial index for the caller to clear) when
     * the checkpoint is absent, truncated, corrupt, or references an unknown file.
     */
    static Result load(final Path dir, final OffHeapIndex index, final FileIdValidator validator) throws IOException {
        final Path path = path(dir);
        if (!Files.exists(path)) {
            return null;
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            final long size = channel.size();
            if (size < HEADER_LENGTH) {
                return null;
            }
            final UnsafeBuffer header = directBuffer(HEADER_LENGTH);
            readFully(channel, header.byteBuffer(), 0, HEADER_LENGTH);
            final long storedCrc = header.getInt(0, BYTE_ORDER) & 0xFFFF_FFFFL;
            final long computedCrc = Checksums.crc32c(header, CHECKSUM_SIZE, HEADER_LENGTH - CHECKSUM_SIZE);
            if (storedCrc != computedCrc || (header.getByte(VERSION_OFFSET) & 0xFF) != Format.CHECKPOINT_VERSION) {
                return null;
            }
            final long entryCount = header.getLong(ENTRY_COUNT_OFFSET, BYTE_ORDER);
            final long maxSequenceNumber = header.getLong(MAX_SEQUENCE_OFFSET, BYTE_ORDER);

            final UnsafeBuffer chunkHeader = directBuffer(CHUNK_HEADER_LENGTH);
            final UnsafeBuffer payload = directBuffer(CHUNK_PAYLOAD_CAPACITY);
            long position = HEADER_LENGTH;
            long loaded = 0;
            while (position < size) {
                if (position + CHUNK_HEADER_LENGTH > size) {
                    return null;
                }
                readFully(channel, chunkHeader.byteBuffer(), position, CHUNK_HEADER_LENGTH);
                final int payloadLen = chunkHeader.getInt(0, BYTE_ORDER);
                final long chunkCrc = chunkHeader.getInt(4, BYTE_ORDER) & 0xFFFF_FFFFL;
                position += CHUNK_HEADER_LENGTH;
                if (payloadLen <= 0 || payloadLen > CHUNK_PAYLOAD_CAPACITY || position + payloadLen > size) {
                    return null;
                }
                readFully(channel, payload.byteBuffer(), position, payloadLen);
                if ((Checksums.crc32c(payload, 0, payloadLen)) != chunkCrc) {
                    return null;
                }
                position += payloadLen;
                loaded = applyChunk(payload, payloadLen, index, validator, loaded);
                if (loaded < 0) {
                    return null;
                }
            }
            if (loaded != entryCount) {
                return null;
            }
            return new Result(entryCount, maxSequenceNumber);
        }
    }

    private static long applyChunk(
            final UnsafeBuffer payload,
            final int payloadLen,
            final OffHeapIndex index,
            final FileIdValidator validator,
            final long loadedSoFar) {
        long loaded = loadedSoFar;
        int offset = 0;
        while (offset < payloadLen) {
            if (offset + ENTRY_FIXED_LENGTH > payloadLen) {
                return -1;
            }
            final int keyLen = payload.getByte(offset) & 0xFF;
            if (keyLen < 1 || keyLen > MAX_KEY_LENGTH) {
                return -1;
            }
            final int fileId = payload.getInt(offset + 1, BYTE_ORDER);
            final int valueOffset = payload.getInt(offset + 5, BYTE_ORDER);
            final int valueSize = payload.getInt(offset + 9, BYTE_ORDER);
            final long sequenceNumber = payload.getLong(offset + 13, BYTE_ORDER);
            final int keyOffset = offset + ENTRY_FIXED_LENGTH;
            if (keyOffset + keyLen > payloadLen || !validator.isKnownFile(fileId)) {
                return -1;
            }
            final byte[] key = new byte[keyLen];
            payload.getBytes(keyOffset, key, 0, keyLen);
            index.put(key, fileId, valueOffset, valueSize, sequenceNumber);
            loaded++;
            offset = keyOffset + keyLen;
        }
        return loaded;
    }

    private static UnsafeBuffer directBuffer(final int capacity) {
        return new UnsafeBuffer(ByteBuffer.allocateDirect(capacity));
    }

    private static void readFully(
            final FileChannel channel, final ByteBuffer buffer, final long position, final int length)
            throws IOException {
        buffer.clear().limit(length);
        long pos = position;
        while (buffer.hasRemaining()) {
            final int read = channel.read(buffer, pos);
            if (read < 0) {
                throw new IOException("Unexpected end of checkpoint at " + pos);
            }
            pos += read;
        }
        buffer.flip();
    }

    /** Streams index entries into fixed-capacity, CRC-framed chunks. Not thread-safe. */
    private static final class Writer implements IndexEntryConsumer {

        private final FileChannel channel;
        private final UnsafeBuffer header = directBuffer(HEADER_LENGTH);
        private final UnsafeBuffer chunkHeader = directBuffer(CHUNK_HEADER_LENGTH);
        private final UnsafeBuffer payload = directBuffer(CHUNK_PAYLOAD_CAPACITY);
        private int payloadPos;
        private long entryCount;
        private long writePosition;

        Writer(final FileChannel channel) {
            this.channel = channel;
        }

        void reserveHeader() throws IOException {
            header.setMemory(0, HEADER_LENGTH, (byte) 0);
            writeFully(header.byteBuffer(), 0, HEADER_LENGTH);
            writePosition = HEADER_LENGTH;
        }

        @Override
        public void accept(
                final byte[] key,
                final int keyLength,
                final int fileId,
                final int valueOffset,
                final int valueSize,
                final long sequenceNumber) {
            final int entryLength = ENTRY_FIXED_LENGTH + keyLength;
            try {
                if (payloadPos + entryLength > CHUNK_PAYLOAD_CAPACITY) {
                    flushChunk();
                }
                payload.putByte(payloadPos, (byte) keyLength);
                payload.putInt(payloadPos + 1, fileId, BYTE_ORDER);
                payload.putInt(payloadPos + 5, valueOffset, BYTE_ORDER);
                payload.putInt(payloadPos + 9, valueSize, BYTE_ORDER);
                payload.putLong(payloadPos + 13, sequenceNumber, BYTE_ORDER);
                payload.putBytes(payloadPos + ENTRY_FIXED_LENGTH, key, 0, keyLength);
                payloadPos += entryLength;
                entryCount++;
            } catch (final IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }

        void finish(final long maxSequenceNumber) throws IOException {
            flushChunk();
            header.putByte(VERSION_OFFSET, (byte) Format.CHECKPOINT_VERSION);
            header.putLong(ENTRY_COUNT_OFFSET, entryCount, BYTE_ORDER);
            header.putLong(MAX_SEQUENCE_OFFSET, maxSequenceNumber, BYTE_ORDER);
            final long crc = Checksums.crc32c(header, CHECKSUM_SIZE, HEADER_LENGTH - CHECKSUM_SIZE);
            header.putInt(0, (int) crc, BYTE_ORDER);
            writeFullyAt(header.byteBuffer(), 0, HEADER_LENGTH, 0);
        }

        private void flushChunk() throws IOException {
            if (payloadPos == 0) {
                return;
            }
            final long crc = Checksums.crc32c(payload, 0, payloadPos);
            chunkHeader.putInt(0, payloadPos, BYTE_ORDER);
            chunkHeader.putInt(4, (int) crc, BYTE_ORDER);
            writeFully(chunkHeader.byteBuffer(), 0, CHUNK_HEADER_LENGTH);
            writeFully(payload.byteBuffer(), 0, payloadPos);
            payloadPos = 0;
        }

        private void writeFully(final ByteBuffer buffer, final int offset, final int length) throws IOException {
            buffer.clear().position(offset).limit(offset + length);
            while (buffer.hasRemaining()) {
                writePosition += channel.write(buffer, writePosition);
            }
        }

        private void writeFullyAt(final ByteBuffer buffer, final int offset, final int length, final long at)
                throws IOException {
            buffer.clear().position(offset).limit(offset + length);
            long pos = at;
            while (buffer.hasRemaining()) {
                pos += channel.write(buffer, pos);
            }
        }
    }
}
