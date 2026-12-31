/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.justrade.halonext.config.HaloDBOptions;
import io.justrade.halonext.config.SyncLevel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class SyncLevelIT {

    private static byte[] key(final int i) {
        return ("key-" + i).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] value(final int i) {
        return ("value-" + i + "-payload").getBytes(StandardCharsets.UTF_8);
    }

    private static HaloDBOptions options(final SyncLevel dataLevel, final SyncLevel catalogLevel) {
        return new HaloDBOptions()
                .setMaxFileSize(256)
                .setMaxTombstoneFileSize(128)
                .setNumberOfRecords(1024)
                .setDataSyncLevel(dataLevel)
                .setCatalogSyncLevel(catalogLevel);
    }

    @ParameterizedTest
    @EnumSource(SyncLevel.class)
    void putGetDeletePersistAtEverySyncLevel(final SyncLevel level, @TempDir final Path dir) throws Exception {
        final int n = 200;
        try (HaloEngine engine = HaloEngine.open(dir, options(level, level))) {
            for (int i = 0; i < n; i++) {
                engine.put(key(i), value(i));
            }
            engine.put(key(0), value(999));
            engine.delete(key(1));
            assertArrayEquals(value(999), engine.get(key(0)));
            assertNull(engine.get(key(1)));
        }

        // Reopen and confirm recovery rebuilds the same state regardless of sync level.
        try (HaloEngine reopened = HaloEngine.open(dir, options(level, level))) {
            assertEquals(n - 1, reopened.size());
            assertArrayEquals(value(999), reopened.get(key(0)));
            assertNull(reopened.get(key(1)));
            for (int i = 2; i < n; i++) {
                assertArrayEquals(value(i), reopened.get(key(i)), "key " + i);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(SyncLevel.class)
    void mixedDataAndCatalogLevelsWork(final SyncLevel catalogLevel, @TempDir final Path dir) throws Exception {
        try (HaloEngine engine = HaloEngine.open(dir, options(SyncLevel.NONE, catalogLevel))) {
            engine.put(key(1), value(1));
            assertArrayEquals(value(1), engine.get(key(1)));
        }
        try (HaloEngine reopened = HaloEngine.open(dir, options(SyncLevel.NONE, catalogLevel))) {
            assertArrayEquals(value(1), reopened.get(key(1)));
        }
    }
}
