/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.examples.finance;

import io.justrade.halonext.api.HaloDBException;
import io.justrade.halonext.api.HaloDBStats;
import io.justrade.halonext.config.HaloDBOptions;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Random;

/**
 * Runnable finance usecase for halo-next: a durable account ledger.
 *
 * <p>Scenario:
 *
 * <ol>
 *   <li>Open N accounts, each with the same opening balance.</li>
 *   <li>Apply M value-conserving random transfers between accounts.</li>
 *   <li>Assert the ledger total is unchanged (no money created or destroyed).</li>
 *   <li>Drain and close a batch of accounts.</li>
 *   <li>Run compaction, then re-check the invariant.</li>
 *   <li><b>Close and reopen the store</b> and assert every balance and the total
 *       survived the restart - the core durability guarantee for money.</li>
 * </ol>
 *
 * <p>Configuration via {@code -Pdir} / {@code -Paccounts} / {@code -Ptransfers}
 * (mapped onto {@code halo.example.*} system properties by the {@code ledgerExample}
 * Gradle task). Exits non-zero if any invariant fails.
 */
public final class LedgerExample {

    private static int checks;
    private static int failures;

    private LedgerExample() {}

    public static void main(final String[] args) throws Exception {
        final Path dir = Path.of(prop("dir", System.getProperty("java.io.tmpdir") + "/halo-ledger"));
        final int accounts = Integer.parseInt(prop("accounts", "2000"));
        final int transfers = Integer.parseInt(prop("transfers", "20000"));
        final long opening = 1_000_00L; // 1000.00 per account, in cents.
        final long expectedTotal = (long) accounts * opening;

        freshDir(dir);

        // Small files + a 50 percent stale threshold so a transfer-heavy run rolls
        // several data files and exercises the compaction agent.
        final HaloDBOptions options = new HaloDBOptions()
                .setMaxFileSize(512 * 1024)
                .setCompactionThresholdPerFile(0.5)
                .setCompactionEnabled(true)
                .setFlushDataSizeBytes(64 * 1024)
                .setNumberOfRecords(2L * accounts);

        System.out.println("== halo-next finance usecase: durable account ledger ==");
        System.out.println("dir=" + dir + " accounts=" + accounts + " transfers=" + transfers
                + " opening=" + AccountState.formatMinor(opening));

        final long[] oracle = new long[accounts]; // balances in minor units.
        final Random rng = new Random(42);

        LedgerStore ledger = LedgerStore.open(dir, options);

        // ---- 1. open accounts --------------------------------------------
        for (int i = 0; i < accounts; i++) {
            ledger.openAccount(id(i), opening);
            oracle[i] = opening;
        }
        System.out.println("[1] opened " + accounts + " accounts, total="
                + AccountState.formatMinor(ledger.totalBalanceMinor()));
        expect("opening total conserved", ledger.totalBalanceMinor() == expectedTotal);

        // ---- 2. random value-conserving transfers ------------------------
        int applied = 0;
        int rejected = 0;
        for (int t = 0; t < transfers; t++) {
            final int from = rng.nextInt(accounts);
            int to = rng.nextInt(accounts);
            if (to == from) {
                to = (to + 1) % accounts;
            }
            if (oracle[from] <= 0) {
                continue;
            }
            final long amount = 1 + (Math.floorMod(rng.nextLong(), oracle[from]));
            try {
                ledger.transfer(id(from), id(to), amount);
                oracle[from] -= amount;
                oracle[to] += amount;
                applied++;
            } catch (final HaloDBException ex) {
                rejected++;
            }
        }
        System.out.println("[2] applied " + applied + " transfers (" + rejected + " rejected)");

        verifyBalances(ledger, oracle, "after transfers");
        expect("total conserved after transfers", ledger.totalBalanceMinor() == expectedTotal);

        // ---- 3. drain + close a batch of accounts ------------------------
        final int closeCount = Math.max(1, accounts / 20);
        final String sink = id(0);
        int closed = 0;
        for (int i = 1; i <= closeCount; i++) {
            final long bal = oracle[i];
            if (bal > 0) {
                ledger.transfer(id(i), sink, bal);
                oracle[0] += bal;
                oracle[i] = 0;
            }
            ledger.closeAccount(id(i));
            closed++;
        }
        System.out.println("[3] drained and closed " + closed + " accounts, live="
                + ledger.accountCount());
        expect("closed accounts are gone", ledger.getAccount(id(1)) == null);
        expect("total conserved after closes", ledger.totalBalanceMinor() == expectedTotal);

        // ---- 4. compaction, then re-check --------------------------------
        ledger.resumeCompaction();
        long waited = 0;
        while (!ledger.isCompactionComplete() && waited < 10_000) {
            Thread.sleep(100);
            waited += 100;
        }
        System.out.println("[4] compaction complete=" + ledger.isCompactionComplete()
                + " (waited " + waited + "ms)");
        verifyBalances(ledger, oracle, "after compaction");
        expect("total conserved after compaction", ledger.totalBalanceMinor() == expectedTotal);

        // ---- 5. durability: close + reopen -------------------------------
        final HaloDBStats before = ledger.stats();
        ledger.close();
        System.out.println("[5] closed store. reopening to prove balances survive restart...");
        ledger = LedgerStore.open(dir, options);

        expect("total conserved after reopen", ledger.totalBalanceMinor() == expectedTotal);
        verifyBalances(ledger, oracle, "AFTER REOPEN (recovery)");

        final HaloDBStats after = ledger.stats();
        System.out.println("[6] reconciliation: total=" + AccountState.formatMinor(ledger.totalBalanceMinor())
                + " expected=" + AccountState.formatMinor(expectedTotal)
                + " liveAccounts=" + after.getSize());
        System.out.println("    stats: dataFiles=" + after.getNumberOfDataFiles()
                + " tombstoneFiles=" + after.getNumberOfTombstoneFiles()
                + " staleBytes=" + after.getTotalStaleBytes()
                + " puts=" + before.getNumberOfPuts() + " gets=" + before.getNumberOfGets()
                + " deletes=" + before.getNumberOfDeletes());
        ledger.close();

        System.out.println();
        System.out.println("checks run : " + checks);
        System.out.println("failures   : " + failures);
        if (failures == 0) {
            System.out.println("RESULT: PASS - ledger balances are conserved and durable across restart.");
        } else {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
    }

    private static void verifyBalances(final LedgerStore ledger, final long[] oracle, final String phase)
            throws HaloDBException {
        int mismatches = 0;
        for (int i = 0; i < oracle.length; i++) {
            final AccountState state = ledger.getAccount(id(i));
            final long actual = state == null ? 0 : state.balanceMinor();
            if (actual != oracle[i]) {
                mismatches++;
                if (mismatches <= 3) {
                    System.out.println("  BALANCE MISMATCH[" + phase + "] " + id(i)
                            + " expected=" + oracle[i] + " actual=" + actual);
                }
            }
        }
        expect(phase + ": all balances match", mismatches == 0);
    }

    private static void expect(final String name, final boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("  CHECK FAILED: " + name);
        }
    }

    private static String id(final int i) {
        return String.format("%08d", i);
    }

    private static String prop(final String name, final String fallback) {
        final String value = System.getProperty("halo.example." + name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void freshDir(final Path dir) {
        try {
            if (Files.exists(dir)) {
                try (var walk = Files.walk(dir)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                        try {
                            Files.delete(p);
                        } catch (final IOException ex) {
                            throw new UncheckedIOException(ex);
                        }
                    });
                }
            }
            Files.createDirectories(dir);
        } catch (final IOException ex) {
            throw new UncheckedIOException("failed to prepare ledger dir " + dir, ex);
        }
    }
}
