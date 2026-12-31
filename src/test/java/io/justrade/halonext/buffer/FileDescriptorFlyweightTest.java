/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.buffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;
import org.agrona.concurrent.UnsafeBuffer;

class FileDescriptorFlyweightTest {

    private static UnsafeBuffer direct(final int size) {
        return new UnsafeBuffer(ByteBuffer.allocateDirect(size));
    }

    @Property
    void roundTrip(
            @ForAll @IntRange(min = 0, max = 255) int version,
            @ForAll @IntRange(min = 0, max = 1) int state,
            @ForAll int fileId,
            @ForAll @LongRange(min = 0) long totalBytes,
            @ForAll @LongRange(min = 0) long staleBytes) {

        final UnsafeBuffer buffer = direct(FileDescriptorFlyweight.LENGTH);

        new FileDescriptorFlyweight()
                .wrap(buffer, 0)
                .version(version)
                .state(state)
                .fileId(fileId)
                .totalBytes(totalBytes)
                .staleBytes(staleBytes)
                .storeChecksum();

        final FileDescriptorFlyweight dec = new FileDescriptorFlyweight().wrap(buffer, 0);
        assertEquals(version, dec.version());
        assertEquals(state, dec.state());
        assertEquals(fileId, dec.fileId());
        assertEquals(totalBytes, dec.totalBytes());
        assertEquals(staleBytes, dec.staleBytes());
        assertTrue(dec.verifyChecksum());
    }

    @Property
    void corruptionDetected(
            @ForAll
                    @IntRange(
                            min = FileDescriptorFlyweight.CHECKSUM_OFFSET + 4,
                            max = FileDescriptorFlyweight.LENGTH - 1)
                    int idx) {
        final UnsafeBuffer buffer = direct(FileDescriptorFlyweight.LENGTH);

        new FileDescriptorFlyweight()
                .wrap(buffer, 0)
                .version(1)
                .state(FileDescriptorFlyweight.STATE_LIVE)
                .fileId(7)
                .totalBytes(4096)
                .staleBytes(128)
                .storeChecksum();

        buffer.putByte(idx, (byte) (buffer.getByte(idx) ^ 0xFF));

        assertFalse(new FileDescriptorFlyweight().wrap(buffer, 0).verifyChecksum());
    }
}
