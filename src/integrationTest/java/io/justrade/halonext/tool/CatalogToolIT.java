/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.justrade.halonext.config.HaloDBOptions;
import io.justrade.halonext.core.HaloEngine;
import io.justrade.halonext.file.FileNames;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CatalogToolIT {

    private static HaloDBOptions options() {
        return new HaloDBOptions().setMaxFileSize(256).setNumberOfRecords(2048).setCompactionEnabled(false);
    }

    private static void populate(final Path dir, final int n) throws Exception {
        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            for (int i = 0; i < n; i++) {
                engine.put(
                        ("key-" + i).getBytes(StandardCharsets.UTF_8),
                        ("value-" + i + "-payload").getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private static String run(final String[] args, final int[] codeOut) throws Exception {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            codeOut[0] = CatalogTool.run(args, out);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void describeListsEveryDescriptor(@TempDir final Path dir) throws Exception {
        populate(dir, 60);
        final int[] code = new int[1];
        final String output = run(new String[] {"describe", dir.toString()}, code);

        assertEquals(0, code[0]);
        assertTrue(output.contains("slots="), output);
        assertTrue(output.contains("live="), output);
        assertTrue(output.contains("file 0 total="), output);
    }

    @Test
    void verifyPassesOnHealthyCatalog(@TempDir final Path dir) throws Exception {
        populate(dir, 60);
        final int[] code = new int[1];
        final String output = run(new String[] {"verify", dir.toString()}, code);

        assertEquals(0, code[0], output);
        assertTrue(output.contains("OK"), output);
        assertTrue(output.contains("descriptors verified"), output);
    }

    @Test
    void verifyFailsWhenADataFileIsMissing(@TempDir final Path dir) throws Exception {
        populate(dir, 60);
        deleteFirstDataFile(dir);

        final int[] code = new int[1];
        final String output = run(new String[] {"verify", dir.toString()}, code);

        assertEquals(1, code[0], output);
        assertTrue(output.contains("FAIL"), output);
        assertTrue(output.contains("FAILED"), output);
    }

    @Test
    void usageReportedForBadArguments(@TempDir final Path dir) throws Exception {
        final int[] code = new int[1];
        final String output = run(new String[] {"describe"}, code);
        assertEquals(2, code[0]);
        assertTrue(output.contains("usage"), output);
    }

    private static void deleteFirstDataFile(final Path dir) throws Exception {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (final Path entry : stream) {
                if (entry.getFileName().toString().endsWith(FileNames.DATA_EXTENSION)) {
                    Files.delete(entry);
                    return;
                }
            }
        }
    }
}
