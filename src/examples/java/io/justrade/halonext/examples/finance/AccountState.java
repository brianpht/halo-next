/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.examples.finance;

import java.nio.ByteBuffer;

/**
 * Immutable snapshot of a ledger account.
 *
 * <p>Balances are held in integer minor units (for example cents) to avoid
 * floating-point rounding error - the cardinal rule of money handling. The value
 * is serialized as a fixed 24-byte, big-endian record:
 *
 * <pre>
 *   offset 0 : long balanceMinor
 *   offset 8 : long version        (monotonic per-account mutation counter)
 *   offset 16: long updatedEpochMs (last mutation wall-clock time)
 * </pre>
 *
 * <p>This is example code (cold path), so it favors clarity over the
 * allocation-free conventions required of the engine hot path.
 */
public final class AccountState {

    /** Serialized size in bytes of an account value. */
    public static final int SERIALIZED_SIZE = Long.BYTES * 3;

    private final String id;
    private final long balanceMinor;
    private final long version;
    private final long updatedEpochMs;

    public AccountState(final String id, final long balanceMinor, final long version, final long updatedEpochMs) {
        this.id = id;
        this.balanceMinor = balanceMinor;
        this.version = version;
        this.updatedEpochMs = updatedEpochMs;
    }

    public String id() {
        return id;
    }

    public long balanceMinor() {
        return balanceMinor;
    }

    public long version() {
        return version;
    }

    public long updatedEpochMs() {
        return updatedEpochMs;
    }

    /** Returns a new state with the balance adjusted by {@code deltaMinor} and the version bumped. */
    public AccountState withDelta(final long deltaMinor, final long nowEpochMs) {
        return new AccountState(id, Math.addExact(balanceMinor, deltaMinor), version + 1, nowEpochMs);
    }

    /** Serializes the balance, version, and timestamp into a fresh 24-byte value. */
    public byte[] toBytes() {
        final ByteBuffer buffer = ByteBuffer.allocate(SERIALIZED_SIZE);
        buffer.putLong(balanceMinor);
        buffer.putLong(version);
        buffer.putLong(updatedEpochMs);
        return buffer.array();
    }

    /** Reconstructs an account state from its key and serialized value. */
    public static AccountState fromBytes(final String id, final byte[] value) {
        if (value == null || value.length != SERIALIZED_SIZE) {
            throw new IllegalArgumentException("corrupt account value for " + id + ": expected " + SERIALIZED_SIZE
                    + " bytes, got " + (value == null ? "null" : value.length));
        }
        final ByteBuffer buffer = ByteBuffer.wrap(value);
        final long balanceMinor = buffer.getLong();
        final long version = buffer.getLong();
        final long updatedEpochMs = buffer.getLong();
        return new AccountState(id, balanceMinor, version, updatedEpochMs);
    }

    /** Formats minor units as a human-readable major-unit amount (for example 100050 -> "1000.50"). */
    public static String formatMinor(final long minor) {
        final long major = minor / 100;
        final long cents = Math.abs(minor % 100);
        return major + "." + (cents < 10 ? "0" + cents : Long.toString(cents));
    }

    @Override
    public String toString() {
        return "Account{" + id + ", balance=" + formatMinor(balanceMinor) + ", v=" + version + "}";
    }
}
