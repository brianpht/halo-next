/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.justrade.halonext.buffer.DbMetaDataFlyweight;
import io.justrade.halonext.buffer.Format;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MetaFileTest {

    @Test
    void v2RoundTripCarriesEpoch(@TempDir final Path dir) throws IOException {
        final Path path = dir.resolve("META");
        MetaFile.write(path, false, false, 4242L, 1 << 20, 7L);
        final MetaFile.Meta meta = MetaFile.read(path);
        assertTrue(meta.valid);
        assertFalse(meta.open);
        assertEquals(4242L, meta.sequenceNumber);
        assertEquals(1 << 20, meta.maxFileSize);
        assertEquals(7L, meta.epoch);
    }

    @Test
    void v1BlockReadsWithZeroEpoch(@TempDir final Path dir) throws IOException {
        final Path path = dir.resolve("META");
        final ByteBuffer bb = ByteBuffer.allocateDirect(DbMetaDataFlyweight.V1_LENGTH);
        final UnsafeBuffer buffer = new UnsafeBuffer(bb);
        final DbMetaDataFlyweight meta = new DbMetaDataFlyweight()
                .wrap(buffer, 0)
                .version(1)
                .open(false)
                .sequenceNumber(123L)
                .ioError(false)
                .maxFileSize(2048);
        final long crc = meta.computeChecksum(DbMetaDataFlyweight.V1_LENGTH);
        buffer.putInt(0, (int) crc, Format.BYTE_ORDER);
        final byte[] v1 = new byte[DbMetaDataFlyweight.V1_LENGTH];
        buffer.getBytes(0, v1);
        Files.write(path, v1);

        final MetaFile.Meta read = MetaFile.read(path);
        assertTrue(read.valid, "a legacy v1 META is still readable");
        assertEquals(123L, read.sequenceNumber);
        assertEquals(2048, read.maxFileSize);
        assertEquals(0L, read.epoch, "a v1 block defaults epoch to 0");
    }

    @Test
    void corruptBlockIsInvalid(@TempDir final Path dir) throws IOException {
        final Path path = dir.resolve("META");
        MetaFile.write(path, true, false, 5L, 4096, 2L);
        final byte[] bytes = Files.readAllBytes(path);
        bytes[bytes.length - 1] ^= (byte) 0xFF; // corrupt the epoch tail
        Files.write(path, bytes);
        assertFalse(MetaFile.read(path).valid);
    }
}
