/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.replication;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.justrade.halonext.core.ChangeConsumer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

class WireProtocolTest {

    private static final class Captured {
        final List<String> events = new ArrayList<>();
        final ChangeConsumer consumer = new ChangeConsumer() {
            @Override
            public void onPut(final byte[] key, final byte[] value, final long seq) {
                events.add("PUT " + new String(key, StandardCharsets.ISO_8859_1) + "="
                        + new String(value, StandardCharsets.ISO_8859_1) + "@" + seq);
            }

            @Override
            public void onDelete(final byte[] key, final long seq) {
                events.add("DEL " + new String(key, StandardCharsets.ISO_8859_1) + "@" + seq);
            }
        };
    }

    @Test
    void putAndDeleteRoundTrip() throws IOException {
        final WireCodec enc = new WireCodec();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(bytes);
        enc.writePut(
                out, "k1".getBytes(StandardCharsets.ISO_8859_1), "value-1".getBytes(StandardCharsets.ISO_8859_1), 7);
        enc.writeDelete(out, "k2".getBytes(StandardCharsets.ISO_8859_1), 9);
        out.flush();

        final Captured captured = new Captured();
        final WireCodec dec = new WireCodec();
        final DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        assertEquals(ReplicationProtocol.MSG_PUT, in.readByte() & 0xFF);
        dec.readPut(in, captured.consumer);
        assertEquals(ReplicationProtocol.MSG_DELETE, in.readByte() & 0xFF);
        dec.readDelete(in, captured.consumer);

        assertEquals(List.of("PUT k1=value-1@7", "DEL k2@9"), captured.events);
    }

    @Test
    void corruptPutFrameIsRejected() throws IOException {
        final WireCodec enc = new WireCodec();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(bytes);
        enc.writePut(
                out, "key".getBytes(StandardCharsets.ISO_8859_1), "payload".getBytes(StandardCharsets.ISO_8859_1), 3);
        out.flush();

        final byte[] raw = bytes.toByteArray();
        raw[raw.length - 1] ^= (byte) 0xFF; // corrupt the last value byte

        final WireCodec dec = new WireCodec();
        final DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
        assertEquals(ReplicationProtocol.MSG_PUT, in.readByte() & 0xFF);
        assertThrows(IOException.class, () -> dec.readPut(in, new Captured().consumer));
    }

    @Property
    void anyPutRoundTrips(
            @ForAll @Size(min = 1, max = 255) final byte[] key,
            @ForAll @Size(max = 2000) final byte[] value,
            @ForAll @IntRange(min = 0, max = Integer.MAX_VALUE) final long sequenceNumber)
            throws IOException {
        final WireCodec enc = new WireCodec();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(bytes);
        enc.writePut(out, key, value, sequenceNumber);
        out.flush();

        final byte[][] got = new byte[2][];
        final long[] seq = new long[1];
        final ChangeConsumer consumer = new ChangeConsumer() {
            @Override
            public void onPut(final byte[] k, final byte[] v, final long s) {
                got[0] = k;
                got[1] = v;
                seq[0] = s;
            }

            @Override
            public void onDelete(final byte[] k, final long s) {}
        };
        final WireCodec dec = new WireCodec();
        final DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        in.readByte();
        dec.readPut(in, consumer);
        assertArrayEquals(key, got[0]);
        assertArrayEquals(value, got[1]);
        assertEquals(sequenceNumber, seq[0]);
    }
}
