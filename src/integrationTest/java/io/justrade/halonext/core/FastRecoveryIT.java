/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.justrade.halonext.config.HaloDBOptions;
import io.justrade.halonext.file.FileNames;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fast recovery from the index checkpoint (ADR-0011). The decisive tests delete the
 * index and tombstone files after a clean close: the data can only be recovered from
 * the checkpoint, so a surviving, correct state proves the fast path was taken.
 */
class FastRecoveryIT {

    private static byte[] key(final int i) {
        return ("key-" + i).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] value(final int i, final int round) {
        return ("value-" + i + "-r" + round).getBytes(StandardCharsets.UTF_8);
    }

    private static HaloDBOptions options() {
        return new HaloDBOptions()
                .setMaxFileSize(512)
                .setMaxTombstoneFileSize(256)
                .setNumberOfRecords(4096)
                .setCompactionEnabled(false);
    }

    private static void deleteByExtension(final Path dir, final String extension) throws Exception {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (final Path entry : stream) {
                if (entry.getFileName().toString().endsWith(extension)) {
                    Files.delete(entry);
                }
            }
        }
    }

    @Test
    void cleanReopenRecoversFromCheckpointAlone(@TempDir final Path dir) throws Exception {
        final int n = 200;
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            for (int i = 0; i < n; i++) {
                engine.put(key(i), value(i, 0));
            }
        }
        assertTrue(Files.exists(dir.resolve(FileNames.CHECKPOINT_FILE)), "checkpoint written on clean close");

        // Remove the authoritative replay inputs: only the checkpoint can rebuild the index now.
        deleteByExtension(dir, FileNames.INDEX_EXTENSION);
        deleteByExtension(dir, FileNames.TOMBSTONE_EXTENSION);

        try (HaloEngine reopened = HaloEngine.open(dir, options())) {
            assertEquals(n, reopened.size(), "every key recovered from the checkpoint");
            for (int i = 0; i < n; i++) {
                assertArrayEquals(value(i, 0), reopened.get(key(i)), "key " + i);
            }
        }
    }

    @Test
    void overwritesAndDeletesSurviveFastRecovery(@TempDir final Path dir) throws Exception {
        final int n = 150;
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            for (int i = 0; i < n; i++) {
                engine.put(key(i), value(i, 0));
            }
            for (int i = 0; i < n; i++) {
                engine.put(key(i), value(i, 1)); // overwrite
            }
            for (int i = 0; i < n; i += 3) {
                engine.delete(key(i)); // delete every third key
            }
        }
        deleteByExtension(dir, FileNames.INDEX_EXTENSION);
        deleteByExtension(dir, FileNames.TOMBSTONE_EXTENSION);

        try (HaloEngine reopened = HaloEngine.open(dir, options())) {
            int expected = 0;
            for (int i = 0; i < n; i++) {
                if (i % 3 == 0) {
                    assertNull(reopened.get(key(i)), "deleted key " + i);
                } else {
                    assertArrayEquals(value(i, 1), reopened.get(key(i)), "key " + i);
                    expected++;
                }
            }
            assertEquals(expected, reopened.size());
        }
    }

    @Test
    void corruptCheckpointFallsBackToFullReplay(@TempDir final Path dir) throws Exception {
        final int n = 120;
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            for (int i = 0; i < n; i++) {
                engine.put(key(i), value(i, 0));
            }
        }
        final Path checkpoint = dir.resolve(FileNames.CHECKPOINT_FILE);
        final byte[] bytes = Files.readAllBytes(checkpoint);
        bytes[bytes.length - 1] ^= 0x7F; // corrupt the last chunk
        Files.write(checkpoint, bytes);

        // Index files are intact, so replay must still recover everything.
        try (HaloEngine reopened = HaloEngine.open(dir, options())) {
            assertEquals(n, reopened.size());
            for (int i = 0; i < n; i++) {
                assertArrayEquals(value(i, 0), reopened.get(key(i)), "key " + i);
            }
        }
    }

    @Test
    void checkpointConsumedOnOpenAndRewrittenOnClose(@TempDir final Path dir) throws Exception {
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            engine.put(key(1), value(1, 0));
        }
        final Path checkpoint = dir.resolve(FileNames.CHECKPOINT_FILE);
        assertTrue(Files.exists(checkpoint), "checkpoint present after close");

        try (HaloEngine reopened = HaloEngine.open(dir, options())) {
            assertFalse(Files.exists(checkpoint), "checkpoint consumed (deleted) on open");
            assertArrayEquals(value(1, 0), reopened.get(key(1)));
        }
        assertTrue(Files.exists(checkpoint), "checkpoint rewritten on the next clean close");
    }

    @Test
    void disabledOptionWritesNoCheckpointButStillRecovers(@TempDir final Path dir) throws Exception {
        final int n = 80;
        final HaloDBOptions noCheckpoint = options().setIndexCheckpointEnabled(false);
        try (HaloEngine engine = HaloEngine.open(dir, noCheckpoint)) {
            for (int i = 0; i < n; i++) {
                engine.put(key(i), value(i, 0));
            }
        }
        assertFalse(Files.exists(dir.resolve(FileNames.CHECKPOINT_FILE)), "no checkpoint when the option is disabled");

        try (HaloEngine reopened = HaloEngine.open(dir, noCheckpoint)) {
            assertEquals(n, reopened.size());
            for (int i = 0; i < n; i++) {
                assertArrayEquals(value(i, 0), reopened.get(key(i)), "key " + i);
            }
        }
    }
}
