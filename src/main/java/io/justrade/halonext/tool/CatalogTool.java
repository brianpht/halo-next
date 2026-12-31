/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.tool;

import io.justrade.halonext.core.CatalogReader;
import io.justrade.halonext.file.FileNames;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Read-only CLI over a halo-next {@code CATALOG} file, modelled on the Aeron Archive
 * tool. Two commands:
 *
 * <ul>
 *   <li>{@code describe <db-directory>} - lists every live descriptor (file id, total
 *       bytes, stale bytes) and the on-disk size of the matching data file.
 *   <li>{@code verify <db-directory>} - checks that no slot is corrupt and that every
 *       descriptor's data file exists and is at least as large as its recorded total.
 *       Exits non-zero on any failure.
 * </ul>
 *
 * <p>The catalog is non-authoritative (the engine rebuilds it from replay on open), so
 * this tool observes and never mutates the database.
 */
public final class CatalogTool {

    private CatalogTool() {}

    public static void main(final String[] args) throws IOException {
        final int code = run(args, System.out);
        if (code != 0) {
            System.exit(code);
        }
    }

    static int run(final String[] args, final PrintStream out) throws IOException {
        if (args.length < 2) {
            printUsage(out);
            return 2;
        }
        final Path dir = Paths.get(args[1]);
        switch (args[0]) {
            case "describe":
                describe(dir, out);
                return 0;
            case "verify":
                return verify(dir, out) ? 0 : 1;
            default:
                printUsage(out);
                return 2;
        }
    }

    private static void describe(final Path dir, final PrintStream out) throws IOException {
        final CatalogReader reader = CatalogReader.open(dir);
        out.println("catalog " + dir.resolve(FileNames.CATALOG_FILE));
        out.println(
                "slots=" + reader.slotCount() + " live=" + reader.liveCount() + " corrupt=" + reader.corruptCount());
        reader.forEach((fileId, totalBytes, staleBytes) -> out.println("file " + fileId + " total=" + totalBytes
                + " stale=" + staleBytes + " data=" + describeFile(dir.resolve(FileNames.dataFile(fileId)))));
    }

    private static boolean verify(final Path dir, final PrintStream out) throws IOException {
        final CatalogReader reader = CatalogReader.open(dir);
        final boolean[] ok = {reader.corruptCount() == 0};
        if (reader.corruptCount() > 0) {
            out.println("FAIL corrupt slots: " + reader.corruptCount());
        }
        reader.forEach((fileId, totalBytes, staleBytes) -> {
            final Path data = dir.resolve(FileNames.dataFile(fileId));
            try {
                if (!Files.exists(data)) {
                    ok[0] = false;
                    out.println("FAIL file " + fileId + " missing " + data.getFileName());
                } else if (Files.size(data) < totalBytes) {
                    ok[0] = false;
                    out.println("FAIL file " + fileId + " size " + Files.size(data) + " < total " + totalBytes);
                }
            } catch (final IOException ex) {
                ok[0] = false;
                out.println("FAIL file " + fileId + " io error " + ex.getMessage());
            }
        });
        out.println(ok[0] ? "OK " + reader.liveCount() + " descriptors verified" : "FAILED");
        return ok[0];
    }

    private static String describeFile(final Path path) {
        try {
            return Files.exists(path) ? Long.toString(Files.size(path)) : "missing";
        } catch (final IOException ex) {
            return "error";
        }
    }

    private static void printUsage(final PrintStream out) {
        out.println("usage: CatalogTool <describe|verify> <db-directory>");
    }
}
