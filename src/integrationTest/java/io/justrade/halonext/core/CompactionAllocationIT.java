/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.management.ThreadMXBean;
import io.justrade.halonext.compaction.CompactionAgent;
import io.justrade.halonext.compaction.RateLimiter;
import io.justrade.halonext.config.HaloDBOptions;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Compaction migrates records buffer-to-buffer, so it allocates no per-record key or
 * value array. This measures heap allocation on the thread that drives a compaction
 * pass and asserts it stays far below what a per-record-array implementation (two
 * arrays per surviving record) would require.
 */
class CompactionAllocationIT {

    private static final int RECORDS = 4000;

    private static byte[] key(final int i) {
        return ("key-" + i).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] value(final int i, final int round) {
        return ("value-" + i + "-round-" + round + "-padding").getBytes(StandardCharsets.UTF_8);
    }

    private static HaloDBOptions options() {
        return new HaloDBOptions()
                .setMaxFileSize(16 * 1024)
                .setNumberOfRecords(8192)
                .setCompactionThresholdPerFile(0.4)
                .setCompactionEnabled(false);
    }

    /** Fills the engine so roughly half of each early file is stale, forcing live records to migrate. */
    private static void populate(final HaloEngine engine) throws Exception {
        for (int i = 0; i < RECORDS; i++) {
            engine.put(key(i), value(i, 0));
        }
        for (int i = 0; i < RECORDS; i += 2) {
            engine.put(key(i), value(i, 1)); // overwrite half -> their old copies go stale
        }
    }

    /** Drains compaction on the calling thread and returns the heap bytes it allocated. */
    private static long drainAndMeasure(final HaloEngine engine, final ThreadMXBean bean) throws Exception {
        final long tid = Thread.currentThread().threadId();
        final CompactionAgent agent = new CompactionAgent(engine, new RateLimiter(0));
        final long before = bean.getThreadAllocatedBytes(tid);
        while (agent.doWork() > 0) {
            // drain the queue on this thread
        }
        final long after = bean.getThreadAllocatedBytes(tid);
        return after - before;
    }

    @Test
    void compactionIsAllocationLeanPerRecord(@TempDir final Path warmupDir, @TempDir final Path dir) throws Exception {
        final ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        assumeTrue(bean.isThreadAllocatedMemorySupported(), "thread allocation metering unavailable");
        bean.setThreadAllocatedMemoryEnabled(true);

        // Warm up the compaction, index, and file paths so JIT compilation does not pollute
        // the measured window.
        try (HaloEngine warmup = HaloEngine.open(warmupDir, options())) {
            populate(warmup);
            drainAndMeasure(warmup, bean);
        }

        try (HaloEngine engine = HaloEngine.open(dir, options())) {
            populate(engine);
            final long allocated = drainAndMeasure(engine, bean);

            assertEquals(RECORDS, engine.size(), "no data lost during compaction");
            for (int i = 0; i < RECORDS; i++) {
                assertArrayEquals(value(i, i % 2 == 0 ? 1 : 0), engine.get(key(i)), "key " + i);
            }

            // Roughly RECORDS/2 live records migrate. A per-record-array implementation would
            // allocate two arrays each (tens of KB); buffer-to-buffer migration stays well under
            // this bound, which scales with file count, not record count.
            final long bound = 64 * 1024;
            assertTrue(allocated < bound, "compaction heap allocation " + allocated + " bytes exceeded bound " + bound);
        }
    }
}
