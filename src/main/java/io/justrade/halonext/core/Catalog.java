/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import io.justrade.halonext.buffer.Checksums;
import io.justrade.halonext.buffer.FileDescriptorFlyweight;
import io.justrade.halonext.buffer.Format;
import io.justrade.halonext.config.SyncLevel;
import io.justrade.halonext.file.FileNames;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.agrona.collections.Int2IntHashMap;
import org.agrona.collections.IntArrayList;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Persistent catalog of per-data-file descriptors, modelled on the Aeron Archive
 * catalog. Each live data file has one fixed-size descriptor slot recording its
 * total and stale bytes; slots carry a CRC32C so a torn or stale write is detected
 * and ignored on read.
 *
 * <p>The catalog is a cold-path, off-hot-path store: it is updated at data-file
 * lifecycle events (create, roll, retire) and at close, never per record. The
 * off-heap index remains rebuilt from the index files on open; the catalog is
 * reconciled to the recovered truth after replay (see {@code HaloEngine.recover}),
 * so a missing or corrupt catalog is always safely rebuilt.
 *
 * <p>Data file ids are monotonic and never reused, so slots are addressed by a
 * dense slot index (reused when a file is retired) and a {@code fileId -> slot}
 * map, rather than by file id directly. All mutators are synchronized; callers may
 * be the single writer thread or the compaction agent.
 */
final class Catalog implements AutoCloseable {

    static final int HEADER_LENGTH = 16;
    static final int SLOT_LENGTH = 32;
    static final int INITIAL_CAPACITY = 64;

    private static final int HEADER_CHECKSUM_OFFSET = 0;
    private static final int HEADER_VERSION_OFFSET = 4;
    private static final int HEADER_SLOT_LENGTH_OFFSET = 5;
    private static final int HEADER_CAPACITY_OFFSET = 7;
    private static final int MISSING = -1;

    private final FileChannel channel;
    private final SyncLevel syncLevel;
    private final FileDescriptorFlyweight descriptor = new FileDescriptorFlyweight();
    private final Int2IntHashMap fileToSlot = new Int2IntHashMap(MISSING);
    private final IntArrayList freeSlots = new IntArrayList();

    private ByteBuffer byteBuffer;
    private UnsafeBuffer buffer;
    private int capacity;
    private int highWater;

    private Catalog(final FileChannel channel, final SyncLevel syncLevel) {
        this.channel = channel;
        this.syncLevel = syncLevel;
    }

    static Catalog open(final Path dir, final SyncLevel syncLevel) throws IOException {
        final Path path = dir.resolve(FileNames.CATALOG_FILE);
        final FileChannel channel =
                FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        final Catalog catalog = new Catalog(channel, syncLevel);
        catalog.load();
        return catalog;
    }

    /**
     * Inserts or updates the descriptor for {@code fileId}. A new slot is allocated
     * (reusing a retired slot when available) on first use of a file id.
     */
    synchronized void upsert(final int fileId, final long totalBytes, final long staleBytes) throws IOException {
        int slot = fileToSlot.get(fileId);
        if (slot == MISSING) {
            slot = allocateSlot();
            fileToSlot.put(fileId, slot);
        }
        descriptor
                .wrap(buffer, slotOffset(slot))
                .version(Format.CATALOG_VERSION)
                .state(FileDescriptorFlyweight.STATE_LIVE)
                .fileId(fileId)
                .totalBytes(totalBytes)
                .staleBytes(staleBytes)
                .storeChecksum();
        writeRegion(slotOffset(slot), SLOT_LENGTH);
    }

    /** Marks the descriptor for {@code fileId} free; its slot is reclaimed for reuse. */
    synchronized void remove(final int fileId) throws IOException {
        final int slot = fileToSlot.remove(fileId);
        if (slot == MISSING) {
            return;
        }
        descriptor
                .wrap(buffer, slotOffset(slot))
                .version(Format.CATALOG_VERSION)
                .state(FileDescriptorFlyweight.STATE_FREE)
                .fileId(fileId)
                .totalBytes(0)
                .staleBytes(0)
                .storeChecksum();
        writeRegion(slotOffset(slot), SLOT_LENGTH);
        freeSlots.addInt(slot);
    }

    /** Drops every descriptor and rewrites the catalog as empty. Used to rebuild from recovered truth. */
    synchronized void clear() throws IOException {
        fileToSlot.clear();
        freeSlots.clear();
        highWater = 0;
        buffer.setMemory(HEADER_LENGTH, buffer.capacity() - HEADER_LENGTH, (byte) 0);
        channel.truncate(HEADER_LENGTH);
        writeRegion(0, buffer.capacity());
    }

    /** Visits every live descriptor in slot order. Allocation-free. */
    synchronized void forEach(final FileDescriptorConsumer visitor) {
        for (int slot = 0; slot < highWater; slot++) {
            descriptor.wrap(buffer, slotOffset(slot));
            if (descriptor.verifyChecksum() && descriptor.state() == FileDescriptorFlyweight.STATE_LIVE) {
                visitor.accept(descriptor.fileId(), descriptor.totalBytes(), descriptor.staleBytes());
            }
        }
    }

    synchronized void flush() throws IOException {
        syncLevel.force(channel);
    }

    @Override
    public synchronized void close() throws IOException {
        if (channel.isOpen()) {
            flush();
            channel.close();
        }
    }

    private int allocateSlot() throws IOException {
        if (!freeSlots.isEmpty()) {
            return freeSlots.removeAt(freeSlots.size() - 1);
        }
        if (highWater == capacity) {
            grow();
        }
        return highWater++;
    }

    private void grow() throws IOException {
        final int newCapacity = capacity * 2;
        final ByteBuffer grown = ByteBuffer.allocateDirect(HEADER_LENGTH + newCapacity * SLOT_LENGTH);
        final UnsafeBuffer grownBuffer = new UnsafeBuffer(grown);
        grownBuffer.putBytes(0, buffer, 0, buffer.capacity());
        this.byteBuffer = grown;
        this.buffer = grownBuffer;
        this.capacity = newCapacity;
        writeHeader();
        writeRegion(0, buffer.capacity());
    }

    private void load() throws IOException {
        final long size = channel.size();
        if (size >= HEADER_LENGTH) {
            final ByteBuffer headerBuffer = ByteBuffer.allocateDirect(HEADER_LENGTH);
            readFully(headerBuffer, 0);
            final UnsafeBuffer header = new UnsafeBuffer(headerBuffer);
            if (headerIsValid(header)) {
                final int storedCapacity = header.getInt(HEADER_CAPACITY_OFFSET, Format.BYTE_ORDER);
                final long expectedSize = (long) HEADER_LENGTH + (long) storedCapacity * SLOT_LENGTH;
                if (storedCapacity > 0 && size >= expectedSize) {
                    initBuffer(storedCapacity);
                    readFully(byteBuffer.clear(), 0);
                    parseSlots();
                    return;
                }
            }
        }
        initNew();
    }

    private boolean headerIsValid(final UnsafeBuffer header) {
        final long stored = header.getInt(HEADER_CHECKSUM_OFFSET, Format.BYTE_ORDER) & 0xFFFF_FFFFL;
        final long computed = Checksums.crc32c(header, Format.CHECKSUM_SIZE, HEADER_LENGTH - Format.CHECKSUM_SIZE);
        final int version = header.getByte(HEADER_VERSION_OFFSET) & 0xFF;
        final int slotLength = header.getShort(HEADER_SLOT_LENGTH_OFFSET, Format.BYTE_ORDER) & 0xFFFF;
        return stored == computed && version == Format.CATALOG_VERSION && slotLength == SLOT_LENGTH;
    }

    private void parseSlots() {
        highWater = capacity;
        for (int slot = 0; slot < capacity; slot++) {
            descriptor.wrap(buffer, slotOffset(slot));
            if (descriptor.verifyChecksum() && descriptor.state() == FileDescriptorFlyweight.STATE_LIVE) {
                fileToSlot.put(descriptor.fileId(), slot);
            } else {
                freeSlots.addInt(slot);
            }
        }
    }

    private void initNew() throws IOException {
        initBuffer(INITIAL_CAPACITY);
        highWater = 0;
        channel.truncate(0);
        writeHeader();
        writeRegion(0, buffer.capacity());
    }

    private void initBuffer(final int slotCapacity) {
        this.capacity = slotCapacity;
        this.byteBuffer = ByteBuffer.allocateDirect(HEADER_LENGTH + slotCapacity * SLOT_LENGTH);
        this.buffer = new UnsafeBuffer(byteBuffer);
    }

    private void writeHeader() {
        buffer.putByte(HEADER_VERSION_OFFSET, (byte) Format.CATALOG_VERSION);
        buffer.putShort(HEADER_SLOT_LENGTH_OFFSET, (short) SLOT_LENGTH, Format.BYTE_ORDER);
        buffer.putInt(HEADER_CAPACITY_OFFSET, capacity, Format.BYTE_ORDER);
        final long crc = Checksums.crc32c(buffer, Format.CHECKSUM_SIZE, HEADER_LENGTH - Format.CHECKSUM_SIZE);
        buffer.putInt(HEADER_CHECKSUM_OFFSET, (int) crc, Format.BYTE_ORDER);
    }

    private void writeRegion(final int offset, final int length) throws IOException {
        final ByteBuffer region = byteBuffer.duplicate();
        region.clear().position(offset).limit(offset + length);
        long position = offset;
        while (region.hasRemaining()) {
            position += channel.write(region, position);
        }
    }

    private void readFully(final ByteBuffer dst, final long position) throws IOException {
        long pos = position;
        while (dst.hasRemaining()) {
            final int read = channel.read(dst, pos);
            if (read < 0) {
                break;
            }
            pos += read;
        }
        dst.flip();
    }

    private static int slotOffset(final int slot) {
        return HEADER_LENGTH + slot * SLOT_LENGTH;
    }
}
