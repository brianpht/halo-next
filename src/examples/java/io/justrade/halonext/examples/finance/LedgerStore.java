/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.examples.finance;

import io.justrade.halonext.api.HaloDB;
import io.justrade.halonext.api.HaloDBException;
import io.justrade.halonext.api.HaloDBKeyIterator;
import io.justrade.halonext.api.HaloDBStats;
import io.justrade.halonext.config.HaloDBOptions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * A durable double-entry ledger built on halo-next.
 *
 * <p>Models the balance store of a payments or trading back office: every account
 * is a key, its serialized {@link AccountState} is the value. The design leans on
 * the engine guarantees that matter most for money:
 *
 * <ul>
 *   <li><b>Durability / crash recovery</b> - a flushed transfer survives restart;
 *       reopening replays the index so no balance is ever lost.</li>
 *   <li><b>Read amplification = 1</b> - a balance lookup is a single disk read.</li>
 *   <li><b>Append-only history</b> - every mutation is a new record, a natural fit
 *       for an auditable ledger; compaction reclaims superseded versions.</li>
 * </ul>
 *
 * <p>Transfers are value-conserving: {@link #transfer} debits one account and
 * credits another by the same amount, so the sum of all balances is invariant.
 * This class is example code and is not on the engine hot path.
 */
public final class LedgerStore implements AutoCloseable {

    private static final String KEY_PREFIX = "acct:";

    private final HaloDB db;

    private LedgerStore(final HaloDB db) {
        this.db = db;
    }

    /** Opens (or recovers) a ledger rooted at {@code directory}. */
    public static LedgerStore open(final Path directory, final HaloDBOptions options) throws HaloDBException {
        return new LedgerStore(HaloDB.open(directory, options));
    }

    /** Opens a new account with an opening balance, or resets an existing one. */
    public void openAccount(final String id, final long openingBalanceMinor) throws HaloDBException {
        if (openingBalanceMinor < 0) {
            throw new IllegalArgumentException("opening balance must be non-negative: " + id);
        }
        final AccountState state = new AccountState(id, openingBalanceMinor, 0, System.currentTimeMillis());
        db.put(key(id), state.toBytes());
    }

    /** Returns the current account state, or {@code null} if the account does not exist. */
    public AccountState getAccount(final String id) throws HaloDBException {
        final byte[] value = db.get(key(id));
        return value == null ? null : AccountState.fromBytes(id, value);
    }

    /** Returns the current balance in minor units; throws if the account is unknown. */
    public long balanceOf(final String id) throws HaloDBException {
        final AccountState state = getAccount(id);
        if (state == null) {
            throw new HaloDBException("no such account: " + id);
        }
        return state.balanceMinor();
    }

    /**
     * Moves {@code amountMinor} from {@code fromId} to {@code toId}.
     *
     * <p>Rejects non-positive amounts, unknown accounts, and overdrafts, so balances
     * stay non-negative and the ledger total is conserved.
     */
    public void transfer(final String fromId, final String toId, final long amountMinor) throws HaloDBException {
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("transfer amount must be positive: " + amountMinor);
        }
        if (fromId.equals(toId)) {
            throw new IllegalArgumentException("cannot transfer to the same account: " + fromId);
        }
        final AccountState from = getAccount(fromId);
        final AccountState to = getAccount(toId);
        if (from == null) {
            throw new HaloDBException("no such source account: " + fromId);
        }
        if (to == null) {
            throw new HaloDBException("no such destination account: " + toId);
        }
        if (from.balanceMinor() < amountMinor) {
            throw new HaloDBException(
                    "insufficient funds in " + fromId + ": have " + AccountState.formatMinor(from.balanceMinor())
                            + ", need " + AccountState.formatMinor(amountMinor));
        }
        final long now = System.currentTimeMillis();
        // Single-writer engine: these two puts are serialized, so the pair is applied
        // without interleaving from other writers.
        db.put(key(fromId), from.withDelta(-amountMinor, now).toBytes());
        db.put(key(toId), to.withDelta(amountMinor, now).toBytes());
    }

    /** Closes an account. Requires a zero balance so money is never destroyed. */
    public void closeAccount(final String id) throws HaloDBException {
        final AccountState state = getAccount(id);
        if (state == null) {
            return;
        }
        if (state.balanceMinor() != 0) {
            throw new HaloDBException("refusing to close non-empty account " + id + ": balance "
                    + AccountState.formatMinor(state.balanceMinor()));
        }
        db.delete(key(id));
    }

    /** Full reconciliation scan: sums every live account balance (minor units). */
    public long totalBalanceMinor() throws HaloDBException {
        long total = 0;
        try (HaloDBKeyIterator it = db.newKeyIterator()) {
            while (it.hasNext()) {
                final String id = new String(it.next(), StandardCharsets.UTF_8).substring(KEY_PREFIX.length());
                total = Math.addExact(total, balanceOf(id));
            }
        }
        return total;
    }

    public long accountCount() {
        return db.size();
    }

    public HaloDBStats stats() throws HaloDBException {
        return db.stats();
    }

    public void resumeCompaction() {
        db.resumeCompaction();
    }

    public boolean isCompactionComplete() {
        return db.isCompactionComplete();
    }

    @Override
    public void close() throws HaloDBException {
        db.close();
    }

    private static byte[] key(final String id) {
        return (KEY_PREFIX + id).getBytes(StandardCharsets.UTF_8);
    }
}
