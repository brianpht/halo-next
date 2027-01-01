/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.justrade.halonext.config.HaloDBOptions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StandbyWaiterIT {

    private static HaloDBOptions options() {
        return new HaloDBOptions().setMaxFileSize(512).setNumberOfRecords(1024);
    }

    @Test
    void standbyAcquiresAfterPrimaryReleases(@TempDir final Path dir) throws Exception {
        final byte[] key = "k".getBytes(StandardCharsets.UTF_8);
        final byte[] value = "v".getBytes(StandardCharsets.UTF_8);
        final HaloDBOptions options = options();

        final HaloDB primary = HaloDB.open(dir, options);
        primary.put(key, value);

        final AtomicReference<HaloDB> acquired = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final Thread waiter = new Thread(() -> {
            try {
                acquired.set(StandbyWaiter.openWhenAvailable(dir, options, 20, 10_000));
            } catch (final Throwable t) {
                error.set(t);
            }
        });
        waiter.start();

        // While the primary holds the mark file, the standby's open is fenced off.
        Thread.sleep(300);
        assertNull(acquired.get(), "standby must wait while the primary holds the directory");
        assertNull(error.get());

        // Releasing the directory lets the standby acquire it and see the primary's data.
        primary.close();
        waiter.join(8_000);
        assertNull(error.get(), "standby acquired without error");
        try (HaloDB standby = acquired.get()) {
            assertNotNull(standby, "standby acquired the directory after release");
            assertArrayEquals(value, standby.get(key), "shared directory preserves the data");
        }
    }
}
