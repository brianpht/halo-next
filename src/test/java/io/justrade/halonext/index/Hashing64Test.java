/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.index;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.Size;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

class Hashing64Test {

    private static long bufferHashAtOffset(final byte[] key, final int offset) {
        final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(key.length + offset + 3));
        buffer.putBytes(offset, key);
        return Hashing64.hash(buffer, offset, key.length);
    }

    @Property(tries = 500)
    void directBufferHashMatchesArrayHash(@ForAll @Size(min = 1, max = 255) final byte[] key) {
        final long arrayHash = Hashing64.hash(key);
        assertEquals(arrayHash, bufferHashAtOffset(key, 0), "offset 0");
        assertEquals(arrayHash, bufferHashAtOffset(key, 7), "non-zero offset");
    }

    @Test
    void matchesAcrossBlockBoundaries() {
        for (final int len : new int[] {1, 7, 8, 9, 15, 16, 17, 31, 32, 33, 128, 255}) {
            final byte[] key = new byte[len];
            for (int i = 0; i < len; i++) {
                key[i] = (byte) (i * 31 + 7);
            }
            assertEquals(Hashing64.hash(key), bufferHashAtOffset(key, 13), "len " + len);
        }
    }
}
