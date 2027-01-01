/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.LongRange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CursorFileTest {

    @Test
    void missingFileReadsAsZero(@TempDir final Path dir) throws IOException {
        assertEquals(0L, CursorFile.read(dir.resolve("cursor")));
    }

    @Test
    void roundTripPersistsCursor(@TempDir final Path dir) throws IOException {
        final Path path = dir.resolve("cursor");
        CursorFile.write(path, 42L);
        assertEquals(42L, CursorFile.read(path));

        CursorFile.write(path, 1_000_000L);
        assertEquals(1_000_000L, CursorFile.read(path), "overwrite replaces the cursor");
    }

    @Test
    void zeroCursorRoundTrips(@TempDir final Path dir) throws IOException {
        final Path path = dir.resolve("cursor");
        CursorFile.write(path, 0L);
        assertEquals(0L, CursorFile.read(path));
    }

    @Test
    void truncatedFileReadsAsZero(@TempDir final Path dir) throws IOException {
        final Path path = dir.resolve("cursor");
        CursorFile.write(path, 99L);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
            channel.truncate(CursorFile.LENGTH - 1);
        }
        assertEquals(0L, CursorFile.read(path), "a short read falls back to a full transfer");
    }

    @Test
    void corruptPayloadReadsAsZero(@TempDir final Path dir) throws IOException {
        final Path path = dir.resolve("cursor");
        CursorFile.write(path, 1234L);
        final ByteBuffer flip = ByteBuffer.allocate(1);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            channel.read(flip, CursorFile.LENGTH - 1);
            flip.flip();
            flip.put(0, (byte) (flip.get(0) ^ 0xFF));
            channel.write(flip.rewind(), CursorFile.LENGTH - 1);
        }
        assertEquals(0L, CursorFile.read(path), "a CRC mismatch falls back to a full transfer");
    }

    @Property
    void anyCursorRoundTrips(@ForAll @LongRange(min = 0, max = Long.MAX_VALUE) final long cursor) throws IOException {
        final Path path = Files.createTempFile("cursor-prop", ".bin");
        try {
            CursorFile.write(path, cursor);
            assertEquals(cursor, CursorFile.read(path));
        } finally {
            Files.deleteIfExists(path);
            Files.deleteIfExists(path.resolveSibling(path.getFileName() + ".tmp"));
        }
    }
}
