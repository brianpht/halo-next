/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import io.justrade.halonext.buffer.FileDescriptorFlyweight;
import io.justrade.halonext.file.FileNames;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Read-only view over a {@code CATALOG} file, independent of a running engine. Used
 * by offline tooling (see {@code io.justrade.halonext.tool.CatalogTool}) to list and
 * verify file descriptors without opening the database.
 *
 * <p>Each fixed-size slot carries a CRC32C, so a torn or stale slot is reported as
 * corrupt rather than trusted. Slots are addressed exactly as {@link Catalog} writes
 * them (a {@value Catalog#HEADER_LENGTH}-byte header followed by
 * {@value Catalog#SLOT_LENGTH}-byte slots).
 */
public final class CatalogReader {

    private final UnsafeBuffer buffer;
    private final int capacity;
    private final FileDescriptorFlyweight descriptor = new FileDescriptorFlyweight();

    private CatalogReader(final UnsafeBuffer buffer, final int capacity) {
        this.buffer = buffer;
        this.capacity = capacity;
    }

    /** Opens the catalog in {@code dir} read-only. A missing catalog opens as empty. */
    public static CatalogReader open(final Path dir) throws IOException {
        final Path path = dir.resolve(FileNames.CATALOG_FILE);
        if (!Files.exists(path)) {
            return new CatalogReader(new UnsafeBuffer(ByteBuffer.allocateDirect(Catalog.HEADER_LENGTH)), 0);
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            final long size = channel.size();
            final ByteBuffer bytes = ByteBuffer.allocateDirect((int) Math.max(size, Catalog.HEADER_LENGTH));
            long position = 0;
            while (bytes.hasRemaining()) {
                final int read = channel.read(bytes, position);
                if (read < 0) {
                    break;
                }
                position += read;
            }
            final int capacity =
                    size >= Catalog.HEADER_LENGTH ? (int) ((size - Catalog.HEADER_LENGTH) / Catalog.SLOT_LENGTH) : 0;
            return new CatalogReader(new UnsafeBuffer(bytes), capacity);
        }
    }

    /** Total number of slots the catalog file can hold. */
    public int slotCount() {
        return capacity;
    }

    /** Number of slots describing a live data file whose checksum verifies. */
    public int liveCount() {
        int count = 0;
        for (int slot = 0; slot < capacity; slot++) {
            descriptor.wrap(buffer, slotOffset(slot));
            if (descriptor.verifyChecksum() && descriptor.state() == FileDescriptorFlyweight.STATE_LIVE) {
                count++;
            }
        }
        return count;
    }

    /** Number of written slots whose checksum fails (a torn or stale write); unused zero slots are ignored. */
    public int corruptCount() {
        int count = 0;
        for (int slot = 0; slot < capacity; slot++) {
            final int offset = slotOffset(slot);
            descriptor.wrap(buffer, offset);
            if (!isZeroSlot(offset) && !descriptor.verifyChecksum()) {
                count++;
            }
        }
        return count;
    }

    private boolean isZeroSlot(final int offset) {
        for (int i = 0; i < Catalog.SLOT_LENGTH; i++) {
            if (buffer.getByte(offset + i) != 0) {
                return false;
            }
        }
        return true;
    }

    /** Visits each live, checksum-valid descriptor in slot order. */
    public void forEach(final FileDescriptorConsumer visitor) {
        for (int slot = 0; slot < capacity; slot++) {
            descriptor.wrap(buffer, slotOffset(slot));
            if (descriptor.verifyChecksum() && descriptor.state() == FileDescriptorFlyweight.STATE_LIVE) {
                visitor.accept(descriptor.fileId(), descriptor.totalBytes(), descriptor.staleBytes());
            }
        }
    }

    private static int slotOffset(final int slot) {
        return Catalog.HEADER_LENGTH + slot * Catalog.SLOT_LENGTH;
    }
}
