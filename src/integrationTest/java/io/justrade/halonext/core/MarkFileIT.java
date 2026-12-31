/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.justrade.halonext.config.HaloDBOptions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MarkFileIT {

    private static final byte[] KEY = "k".getBytes(StandardCharsets.UTF_8);
    private static final byte[] VALUE = "v".getBytes(StandardCharsets.UTF_8);

    private static HaloDBOptions options() {
        return new HaloDBOptions().setNumberOfRecords(64).setMarkFileTimeoutMs(60_000);
    }

    @Test
    void rejectsSecondOpenWhileLive(@TempDir final Path dir) throws Exception {
        try (HaloEngine live = HaloEngine.open(dir, options())) {
            live.put(KEY, VALUE);
            assertTrue(Files.isDirectory(dir.resolve(HaloMarkFile.MARK_DIR)), "mark subdirectory should exist");
            assertThrows(IllegalStateException.class, () -> HaloEngine.open(dir, options()));
        }
    }

    @Test
    void reopensAfterCleanClose(@TempDir final Path dir) throws Exception {
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            engine.put(KEY, VALUE);
        }
        try (HaloEngine reopened = HaloEngine.open(dir, options())) {
            assertArrayEquals(VALUE, reopened.get(KEY));
        }
    }

    @Test
    void disabledMarkFileAllowsConcurrentOpen(@TempDir final Path dir) throws Exception {
        final HaloDBOptions options = options().setMarkFileEnabled(false);
        try (HaloEngine first = HaloEngine.open(dir, options)) {
            first.put(KEY, VALUE);
            final HaloEngine second = assertDoesNotThrow(() -> HaloEngine.open(dir, options));
            second.close();
        }
    }
}
