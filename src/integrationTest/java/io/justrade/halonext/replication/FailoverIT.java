/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.replication;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.justrade.halonext.api.Arbiter;
import io.justrade.halonext.api.HaloDB;
import io.justrade.halonext.api.HaloDBException;
import io.justrade.halonext.config.HaloDBOptions;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FailoverIT {

    private static HaloDBOptions options() {
        return new HaloDBOptions().setMaxFileSize(512).setNumberOfRecords(1024);
    }

    @Test
    void promoteBumpsEpochAndPersistsAcrossReopen(@TempDir final Path dir) throws Exception {
        try (HaloDB db = HaloDB.open(dir, options())) {
            assertEquals(0, db.epoch(), "fresh engine starts at epoch 0");
            assertEquals(1, db.promote());
            assertEquals(2, db.promote());
            assertEquals(2, db.epoch());
        }
        // The epoch (META v2) survives a clean reopen.
        try (HaloDB db = HaloDB.open(dir, options())) {
            assertEquals(2, db.epoch(), "epoch restored from META on reopen");
        }
    }

    @Test
    void arbiterCanDenyPromotion(@TempDir final Path dir) throws Exception {
        try (HaloDB db = HaloDB.open(dir, options())) {
            assertThrows(HaloDBException.class, () -> db.promote(() -> false));
            assertEquals(0, db.epoch(), "a denied promotion does not bump the epoch");
            assertEquals(1, db.promote(Arbiter.ALWAYS), "a granted promotion proceeds");
            assertEquals(1, db.epoch());
        }
    }

    @Test
    void handshakeDeliversSourceEpochForFencing(@TempDir final Path newDir, @TempDir final Path oldDir)
            throws Exception {
        try (HaloDB newPrimary = HaloDB.open(newDir, options());
                HaloDB oldPrimary = HaloDB.open(oldDir, options())) {

            // A failover promoted the new primary to a higher generation.
            newPrimary.promote();
            assertEquals(1, newPrimary.epoch());
            assertEquals(0, oldPrimary.epoch());

            try (ReplicationServer server = new ReplicationServer(newPrimary, 0)) {
                server.start();
                try (ReplicationClient client = new ReplicationClient("localhost", server.port())) {
                    client.headSequenceNumber(); // forces the connect + handshake
                    assertEquals(1, client.sourceEpoch(), "handshake delivers the source epoch");
                    assertTrue(
                            client.sourceEpoch() > oldPrimary.epoch(),
                            "a superseded old primary can detect a higher epoch and step down");
                }
            }
        }
    }
}
