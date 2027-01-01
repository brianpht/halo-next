/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

import io.justrade.halonext.buffer.RecordFlyweight;
import io.justrade.halonext.buffer.TombstoneFlyweight;
import io.justrade.halonext.compaction.CompactionAgent;
import io.justrade.halonext.compaction.CompactionTarget;
import io.justrade.halonext.compaction.RateLimiter;
import io.justrade.halonext.config.HaloDBOptions;
import io.justrade.halonext.file.DataFile;
import io.justrade.halonext.file.DbDirectory;
import io.justrade.halonext.file.FileNames;
import io.justrade.halonext.file.IndexFile;
import io.justrade.halonext.file.TombstoneFile;
import io.justrade.halonext.index.OffHeapIndex;
import io.justrade.halonext.index.RecordLocation;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import org.agrona.CloseHelper;
import org.agrona.ErrorHandler;
import org.agrona.MutableDirectBuffer;
import org.agrona.collections.Int2IntHashMap;
import org.agrona.collections.IntArrayList;
import org.agrona.collections.IntHashSet;
import org.agrona.collections.Long2LongHashMap;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.MessageHandler;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import org.agrona.concurrent.SystemEpochClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.ManyToOneRingBuffer;
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor;
import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersReader;

/**
 * Single-writer, multi-reader storage engine. Writes are serialized by one lock
 * and appended sequentially; reads resolve the latest version through the off-heap
 * index and perform a single disk read (read amplification = 1). A background
 * compaction agent reclaims stale space out of place.
 *
 * <p>This is the internal engine. The public facade lives in the api package.
 */
public final class HaloEngine implements AutoCloseable, CompactionTarget {

    private static final int HEADER = RecordFlyweight.HEADER_LENGTH;
    private static final int TOMBSTONE_HEADER = TombstoneFlyweight.HEADER_LENGTH;
    private static final int COMPACTION_MESSAGE = 1;
    private static final int QUEUE_CAPACITY = 1 << 16;

    /** Sentinel for "no recorded max sequence" in {@link #fileMaxSequence} (never skip such a file). */
    private static final long UNKNOWN_SEQUENCE = -1;

    private final DbDirectory directory;
    private final HaloDBOptions options;
    private final OffHeapIndex index;
    private final HaloMarkFile markFile;
    private final Catalog catalog;

    private final ReentrantLock writeLock = new ReentrantLock();
    private final Object fileMutex = new Object();
    private final RecordLocation writerScratch = new RecordLocation();
    private final Int2IntHashMap staleBytesPerFile = new Int2IntHashMap(0);

    // Per-file maximum sequence number, keyed by global file id, for the incremental
    // change feed (docs/decisions/0013-incremental-change-feed.md). Holds a safe upper
    // bound for immutable (rolled or retired-pending) data, compaction, and tombstone
    // files; replayFrom skips any such file whose max sequence is below the requested
    // cursor. It is an in-memory index rebuilt on open (from the index and tombstone
    // replay), never persisted, so it carries no on-disk format. All mutations happen
    // under writeLock (or single-threaded during recovery); the current write,
    // compaction, and tombstone files are mutable and are never skipped, so they are
    // deliberately absent until they roll.
    private final Long2LongHashMap fileMaxSequence = new Long2LongHashMap(UNKNOWN_SEQUENCE);
    private long currentWriteFileMaxSequence;
    private long currentTombstoneFileMaxSequence;
    private long compactionFileMaxSequence;
    private int lastReplayFilesScanned;

    // Compaction work queue (serialized writer-side producers; single consumer: the agent).
    private final ManyToOneRingBuffer compactionQueue = new ManyToOneRingBuffer(
            new UnsafeBuffer(ByteBuffer.allocateDirect(QUEUE_CAPACITY + RingBufferDescriptor.TRAILER_LENGTH)));
    private final UnsafeBuffer enqueueBuffer = new UnsafeBuffer(new byte[Integer.BYTES]);
    private final IntHashSet queuedFiles = new IntHashSet();
    private final MessageHandler pollHandler = this::onPolledFileId;

    private final UnsafeBuffer countersBuffer =
            new UnsafeBuffer(ByteBuffer.allocateDirect(4 * CountersReader.COUNTER_LENGTH));
    private final AtomicCounter putCounter = new AtomicCounter(countersBuffer, 0);
    private final AtomicCounter getCounter = new AtomicCounter(countersBuffer, 1);
    private final AtomicCounter deleteCounter = new AtomicCounter(countersBuffer, 2);

    private volatile DataFile[] readFiles;

    // Compaction pause handshake (single-writer: only the agent flips compactionActive).
    // pauseLock serializes "start a work unit" against "request a pause", so a pause that
    // arrives after a file is polled but before compaction finishes always waits for it.
    // pauseCount reference-counts overlapping pause holders (for example a live iterator plus
    // a concurrent snapshot); compaction only resumes when the last holder releases. See
    // docs/decisions/0005-compaction-pause-handshake.md. pauseRequested mirrors pauseCount > 0
    // so the rate-limit abort supplier can read it lock-free.
    private final ReentrantLock pauseLock = new ReentrantLock();
    private final Condition compactionIdle = pauseLock.newCondition();
    private int pauseCount;
    private volatile boolean pauseRequested;
    private volatile boolean compactionActive;
    private int polledFileId = -1;
    private long totalStaleBytes;

    private DataFile currentWriteFile;
    private IndexFile currentIndexFile;
    private TombstoneFile currentTombstoneFile;
    private DataFile compactionWriteFile;
    private IndexFile compactionIndexFile;

    private AgentRunner compactionRunner;
    private AgentRunner heartbeatRunner;

    private long nextSequenceNumber;
    private long epoch;
    private int nextFileId;
    private boolean closed;

    private HaloEngine(
            final DbDirectory directory,
            final HaloDBOptions options,
            final OffHeapIndex index,
            final HaloMarkFile markFile,
            final Catalog catalog) {
        this.directory = directory;
        this.options = options;
        this.index = index;
        this.markFile = markFile;
        this.catalog = catalog;
    }

    public static HaloEngine open(final Path path, final HaloDBOptions options) throws IOException {
        final DbDirectory directory = DbDirectory.open(path);
        final HaloMarkFile markFile = options.isMarkFileEnabled()
                ? new HaloMarkFile(path, options.getMarkFileTimeoutMs(), SystemEpochClock.INSTANCE)
                : null;
        Catalog catalog = null;
        try {
            catalog = Catalog.open(directory.path(), options.getCatalogSyncLevel());
            final OffHeapIndex index = new OffHeapIndex(
                    options.getNumberOfRecords(), options.isUseMemoryPool(), options.getFixedKeySize());
            final HaloEngine engine = new HaloEngine(directory, options, index, markFile, catalog);
            engine.recover();
            engine.startHeartbeat();
            engine.startCompaction();
            return engine;
        } catch (final IOException | RuntimeException | Error e) {
            CloseHelper.quietClose(catalog);
            CloseHelper.quietClose(markFile);
            throw e;
        }
    }

    public boolean put(final byte[] key, final byte[] value) throws IOException {
        requireValidKey(key);
        writeLock.lock();
        try {
            ensureOpen();
            final long sequenceNumber = nextSequenceNumber++;
            final int recordLength = HEADER + key.length + value.length;
            if (!currentWriteFile.hasCapacityFor(recordLength)) {
                rollWriteFile();
            }
            final int recordOffset = currentWriteFile.appendRecord(key, value, sequenceNumber);
            currentIndexFile.write(key, recordLength, recordOffset, sequenceNumber);
            final int valueOffset = recordOffset + HEADER + key.length;

            if (index.get(key, writerScratch)) {
                markStale(writerScratch.fileId(), HEADER + key.length + writerScratch.valueSize());
            }
            index.put(key, currentWriteFile.fileId(), valueOffset, value.length, sequenceNumber);
            currentWriteFileMaxSequence = sequenceNumber;
            putCounter.increment();
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    public byte[] get(final byte[] key) throws IOException {
        getCounter.increment();
        final RecordLocation location = new RecordLocation();
        for (int attempt = 0; attempt < 5; attempt++) {
            if (!index.get(key, location)) {
                return null;
            }
            final DataFile[] files = readFiles;
            final int fileId = location.fileId();
            if (fileId >= files.length || files[fileId] == null) {
                continue; // file is being compacted; re-resolve to its new location
            }
            try {
                return files[fileId].readValue(location.valueOffset(), location.valueSize());
            } catch (final ClosedChannelException retryable) {
                // The file was retired mid-read; re-resolve and retry.
            }
        }
        return null;
    }

    public boolean delete(final byte[] key) throws IOException {
        requireValidKey(key);
        writeLock.lock();
        try {
            ensureOpen();
            if (!index.get(key, writerScratch)) {
                return false;
            }
            final long sequenceNumber = nextSequenceNumber++;
            final int entryLength = TOMBSTONE_HEADER + key.length;
            if (currentTombstoneFile == null || !currentTombstoneFile.hasCapacityFor(entryLength)) {
                rollTombstoneFile();
            }
            currentTombstoneFile.write(key, sequenceNumber);
            currentTombstoneFileMaxSequence = sequenceNumber;
            markStale(writerScratch.fileId(), HEADER + key.length + writerScratch.valueSize());
            index.remove(key);
            deleteCounter.increment();
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    public long size() {
        return index.size();
    }

    /**
     * Returns the engine head sequence number: the latest sequence number assigned to a
     * mutation, or {@code 0} on a fresh engine. Cheap (O(1), no scan); used by the
     * replication follower to measure lag without applying a delta.
     */
    public long headSequenceNumber() {
        writeLock.lock();
        try {
            ensureOpen();
            return nextSequenceNumber - 1;
        } finally {
            writeLock.unlock();
        }
    }

    /** Returns the replication epoch (generation) from META; 0 unless promotion bumped it (ADR-0015). */
    public long epoch() {
        writeLock.lock();
        try {
            ensureOpen();
            return epoch;
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Bumps and durably persists the replication epoch, marking this engine a new primary
     * generation (ADR-0015). A node that later observes a higher epoch than its own steps
     * down, which prevents persistent split-brain after a failover. Returns the new epoch.
     */
    public long promote() throws IOException {
        writeLock.lock();
        try {
            ensureOpen();
            epoch++;
            MetaFile.write(directory.metaFile(), true, false, nextSequenceNumber, options.getMaxFileSize(), epoch);
            return epoch;
        } finally {
            writeLock.unlock();
        }
    }

    public boolean isCompactionComplete() {
        return compactionQueue.size() == 0 && !compactionActive;
    }

    /**
     * Stops the agent from starting new compactions and waits for any in-flight compaction
     * to finish. Pauses are reference-counted: each call must be balanced by a matching
     * {@link #resumeCompaction()}, and compaction stays quiescent until the last holder
     * resumes. This lets overlapping holders (for example a live iterator and a concurrent
     * snapshot) nest safely without one holder's resume releasing the other's pause. Once
     * this returns, {@code pauseRequested} stays set so no new work unit can start, and
     * {@code compactionActive} is false, so callers observe a quiescent compaction state.
     */
    public void pauseCompaction() {
        pauseLock.lock();
        try {
            pauseCount++;
            pauseRequested = true;
            while (compactionActive) {
                compactionIdle.awaitUninterruptibly();
            }
        } finally {
            pauseLock.unlock();
        }
    }

    /**
     * Releases one pause holder. Compaction resumes only when the count reaches zero, so a
     * resume by one holder never clears a pause still held by another. Extra resumes beyond
     * the outstanding holder count are ignored, keeping compaction paused rather than resuming
     * early (correctness over throughput).
     */
    public void resumeCompaction() {
        pauseLock.lock();
        try {
            if (pauseCount > 0 && --pauseCount == 0) {
                pauseRequested = false;
            }
        } finally {
            pauseLock.unlock();
        }
    }

    public long numberOfPuts() {
        return putCounter.get();
    }

    public long numberOfGets() {
        return getCounter.get();
    }

    public long numberOfDeletes() {
        return deleteCounter.get();
    }

    public void resetStats() {
        putCounter.set(0);
        getCounter.set(0);
        deleteCounter.set(0);
    }

    public int numberOfDataFiles() {
        int count = 0;
        for (final DataFile file : readFiles) {
            if (file != null) {
                count++;
            }
        }
        return count;
    }

    public int numberOfTombstoneFiles() throws IOException {
        return directory.listTombstoneFileIds().length;
    }

    public long totalStaleBytes() {
        writeLock.lock();
        try {
            return totalStaleBytes;
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Visits the per-data-file descriptors from the catalog with current live values:
     * each file's total bytes and stale bytes. Stale bytes reflect the current in-memory
     * accounting and open files report their live size. Cold path; do not call on the hot
     * path.
     */
    public void forEachFileDescriptor(final FileDescriptorConsumer visitor) {
        writeLock.lock();
        try {
            final DataFile[] files = readFiles;
            catalog.forEach((fileId, totalBytes, staleBytes) -> {
                final DataFile file = fileId < files.length ? files[fileId] : null;
                final long total = file != null ? file.writeOffset() : totalBytes;
                visitor.accept(fileId, total, staleBytesPerFile.get(fileId));
            });
        } finally {
            writeLock.unlock();
        }
    }

    /** Returns true if the index still maps {@code key} to exactly this file and version. */
    public boolean isLiveVersion(final byte[] key, final int fileId, final long sequenceNumber) {
        final RecordLocation location = new RecordLocation();
        return index.get(key, location) && location.fileId() == fileId && location.sequenceNumber() == sequenceNumber;
    }

    /**
     * Streams a change delta to {@code consumer}: the latest surviving value of every
     * key whose live version has a sequence number greater than or equal to
     * {@code fromSequence}, followed by a delete for every key removed (and not
     * re-added) at or after {@code fromSequence}. Applying the delta to a replica that
     * was consistent as of {@code fromSequence} converges it to this engine's current
     * state. This is a cold-path operation: compaction is paused for its duration so
     * files are not retired under the cursor, but writers are not blocked.
     *
     * <p>Returns the engine head sequence (the latest assigned sequence number) at the
     * start of the call; pass {@code head + 1} to the next call to resume. Call with
     * {@code fromSequence <= 1} for a full state transfer.
     *
     * <p>The scan is incremental: an immutable data or tombstone file whose highest
     * sequence number is below {@code fromSequence} cannot contain a new record and is
     * skipped entirely, so the feed cost scales with the size of the delta rather than
     * the dataset (docs/decisions/0013-incremental-change-feed.md). The mutable current
     * write, compaction, and tombstone files are always scanned.
     *
     * @param fromSequence the lowest source sequence number to include.
     * @param consumer receives put and delete events.
     * @return the engine head sequence at the start of the replay.
     */
    public long replayFrom(final long fromSequence, final ChangeConsumer consumer) throws IOException {
        pauseCompaction();
        try {
            final IntArrayList dataFilesToScan = new IntArrayList();
            final IntArrayList tombstoneFilesToScan = new IntArrayList();
            final int[] allTombstoneFileIds = directory.listTombstoneFileIds();
            final long head;
            writeLock.lock();
            try {
                ensureOpen();
                head = nextSequenceNumber - 1;
                final int currentWriteId = currentWriteFile != null ? currentWriteFile.fileId() : -1;
                final int currentCompactionId = compactionWriteFile != null ? compactionWriteFile.fileId() : -1;
                final int currentTombstoneId = currentTombstoneFile != null ? currentTombstoneFile.fileId() : -1;
                for (final int fileId : snapshotFileIds()) {
                    if (fileId == currentWriteId
                            || fileId == currentCompactionId
                            || fileMayContain(fileId, fromSequence)) {
                        dataFilesToScan.addInt(fileId);
                    }
                }
                for (final int tombstoneFileId : allTombstoneFileIds) {
                    if (tombstoneFileId == currentTombstoneId || fileMayContain(tombstoneFileId, fromSequence)) {
                        tombstoneFilesToScan.addInt(tombstoneFileId);
                    }
                }
            } finally {
                writeLock.unlock();
            }
            lastReplayFilesScanned = dataFilesToScan.size() + tombstoneFilesToScan.size();

            final RecordLocation location = new RecordLocation();
            for (int i = 0; i < dataFilesToScan.size(); i++) {
                final int fileId = dataFilesToScan.getInt(i);
                final DataFile file = dataFileForRead(fileId);
                if (file == null) {
                    continue;
                }
                final DataFile.RecordIterator it = file.iterator();
                while (it.next()) {
                    final long sequenceNumber = it.sequenceNumber();
                    if (sequenceNumber < fromSequence) {
                        continue;
                    }
                    final byte[] key = new byte[it.keySize()];
                    it.copyKey(key);
                    if (index.get(key, location)
                            && location.fileId() == fileId
                            && location.sequenceNumber() == sequenceNumber) {
                        final byte[] value = new byte[it.valueSize()];
                        it.copyValue(value);
                        consumer.onPut(key, value, sequenceNumber);
                    }
                }
            }
            for (int i = 0; i < tombstoneFilesToScan.size(); i++) {
                final int tombstoneFileId = tombstoneFilesToScan.getInt(i);
                try (TombstoneFile tombstoneFile = TombstoneFile.openForRead(directory.path(), tombstoneFileId)) {
                    final TombstoneFile.TombstoneFileIterator it = tombstoneFile.iterator();
                    while (it.next()) {
                        final long sequenceNumber = it.sequenceNumber();
                        if (sequenceNumber < fromSequence) {
                            continue;
                        }
                        final byte[] key = new byte[it.keySize()];
                        it.copyKey(key);
                        if (!index.get(key, location)) {
                            consumer.onDelete(key, sequenceNumber);
                        }
                    }
                }
            }
            return head;
        } finally {
            resumeCompaction();
        }
    }

    /**
     * Returns true if the file with {@code fileId} could hold a record at or after
     * {@code fromSequence}. A file with no recorded max sequence (the mutable current
     * files, or tombstone files after a fast recovery) is always scanned. Callers must
     * hold {@link #writeLock}.
     */
    private boolean fileMayContain(final int fileId, final long fromSequence) {
        final long max = fileMaxSequence.get(fileId);
        return max == UNKNOWN_SEQUENCE || max >= fromSequence;
    }

    /** Number of files scanned (not skipped) by the most recent {@link #replayFrom}; for tests. */
    int lastReplayFilesScanned() {
        return lastReplayFilesScanned;
    }

    /** Ids of all currently readable data files, for iteration. */
    public int[] snapshotFileIds() {
        final DataFile[] files = readFiles;
        int count = 0;
        for (final DataFile file : files) {
            if (file != null) {
                count++;
            }
        }
        final int[] ids = new int[count];
        int i = 0;
        for (int id = 0; id < files.length; id++) {
            if (files[id] != null) {
                ids[i++] = id;
            }
        }
        return ids;
    }

    public DataFile dataFileForRead(final int fileId) {
        final DataFile[] files = readFiles;
        return fileId < files.length ? files[fileId] : null;
    }

    public Path getSnapshotDirectory() {
        return directory.path().resolve("snapshot");
    }

    /** Captures a consistent snapshot of the database files by hard-linking (or copying) them. */
    public boolean snapshot() throws IOException {
        pauseCompaction();
        try {
            writeLock.lock();
            try {
                currentWriteFile.flush();
                currentIndexFile.flush();
                if (currentTombstoneFile != null) {
                    currentTombstoneFile.flush();
                }
                if (compactionWriteFile != null) {
                    compactionWriteFile.flush();
                }
                if (compactionIndexFile != null) {
                    compactionIndexFile.flush();
                }
            } finally {
                writeLock.unlock();
            }
            final Path snapshotDir = getSnapshotDirectory();
            deleteRecursively(snapshotDir);
            Files.createDirectories(snapshotDir);
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory.path())) {
                for (final Path entry : stream) {
                    final String name = entry.getFileName().toString();
                    if (Files.isRegularFile(entry) && isDatabaseFile(name)) {
                        linkOrCopy(entry, snapshotDir.resolve(name));
                    }
                }
            }
            return true;
        } finally {
            resumeCompaction();
        }
    }

    public boolean clearSnapshot() throws IOException {
        deleteRecursively(getSnapshotDirectory());
        return true;
    }

    @Override
    public void close() throws IOException {
        CloseHelper.quietClose(compactionRunner);
        CloseHelper.quietClose(heartbeatRunner);
        writeLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            try {
                snapshotCatalogLocked();
                catalog.flush();
            } catch (final IOException ignored) {
                // Catalog is non-authoritative (rebuilt from replay on open); never block close on it.
            }
            CloseHelper.quietClose(currentIndexFile);
            CloseHelper.quietClose(compactionIndexFile);
            CloseHelper.quietClose(currentTombstoneFile);
            final DataFile[] files = readFiles;
            for (final DataFile file : files) {
                CloseHelper.quietClose(file);
            }
            writeIndexCheckpoint();
            MetaFile.write(directory.metaFile(), false, false, nextSequenceNumber, options.getMaxFileSize(), epoch);
            directory.sync();
            if (options.isCleanUpInMemoryIndexOnClose()) {
                index.close();
            }
            CloseHelper.quietClose(catalog);
            CloseHelper.quietClose(markFile);
        } finally {
            writeLock.unlock();
        }
    }

    // --- CompactionTarget ---

    @Override
    public int beginCompaction() {
        pauseLock.lock();
        try {
            if (pauseRequested) {
                return -1;
            }
            final int fileId = pollNextFileId();
            if (fileId >= 0) {
                compactionActive = true;
            }
            return fileId;
        } finally {
            pauseLock.unlock();
        }
    }

    @Override
    public void endCompaction() {
        pauseLock.lock();
        try {
            compactionActive = false;
            compactionIdle.signalAll();
        } finally {
            pauseLock.unlock();
        }
    }

    @Override
    public boolean isPausePending() {
        return pauseRequested;
    }

    private int pollNextFileId() {
        polledFileId = -1;
        compactionQueue.read(pollHandler, 1);
        if (polledFileId >= 0) {
            writeLock.lock();
            try {
                queuedFiles.remove(polledFileId);
            } finally {
                writeLock.unlock();
            }
        }
        return polledFileId;
    }

    @Override
    public long fileSizeBytes(final int fileId) {
        final DataFile[] files = readFiles;
        if (fileId >= files.length || files[fileId] == null) {
            return 0;
        }
        return files[fileId].writeOffset();
    }

    @Override
    public void compact(final int fileId) throws IOException {
        if (isUncompactable(fileId)) {
            return;
        }
        final DataFile source = readFiles[fileId];
        if (source == null) {
            return;
        }
        final RecordLocation location = new RecordLocation();
        final DataFile.RecordIterator it = source.iterator();
        while (it.next()) {
            final UnsafeBuffer buffer = it.buffer();
            final int keyOffset = it.keyOffset();
            final int keySize = it.keySize();
            final long sequenceNumber = it.sequenceNumber();
            if (index.get(buffer, keyOffset, keySize, location)
                    && location.fileId() == fileId
                    && location.sequenceNumber() == sequenceNumber) {
                migrateRecord(it, buffer, keyOffset, keySize, sequenceNumber);
            }
        }
        retireFile(fileId, source);
    }

    // --- recovery and file management ---

    private void recover() throws IOException {
        final MetaFile.Meta meta = MetaFile.read(directory.metaFile());
        epoch = meta.valid ? meta.epoch : 0L;
        boolean recovered = false;
        if (meta.valid && !meta.open && options.isIndexCheckpointEnabled()) {
            recovered = tryFastRecover(meta);
        }
        if (!recovered) {
            fullReplay();
        }
        rebuildDataFileMaxSequenceFromIndex();

        openNewWriteFile();
        MetaFile.write(directory.metaFile(), true, false, nextSequenceNumber, options.getMaxFileSize(), epoch);
        rebuildCatalog();
        // The checkpoint describes the just-recovered clean state; once the engine is
        // open and mutable it no longer matches, so consume it. A fresh one is written on
        // the next clean close.
        Files.deleteIfExists(IndexCheckpoint.path(directory.path()));
    }

    /**
     * Rebuilds the index from the index checkpoint written on the last clean close,
     * skipping index and tombstone replay. Returns false (restoring an empty index and
     * closing any files it opened) on any absence, truncation, corruption, or reference
     * to a missing file, so the caller falls back to the authoritative {@link #fullReplay()}.
     */
    private boolean tryFastRecover(final MetaFile.Meta meta) throws IOException {
        final int[] dataFileIds = directory.listDataFileIds();
        int maxId = -1;
        for (final int id : dataFileIds) {
            maxId = Math.max(maxId, id);
        }
        final DataFile[] files = new DataFile[maxId + 2];
        for (final int id : dataFileIds) {
            files[id] = DataFile.openForRead(directory.path(), id);
        }

        IndexCheckpoint.Result result = null;
        try {
            result = IndexCheckpoint.load(
                    directory.path(), index, fileId -> fileId >= 0 && fileId < files.length && files[fileId] != null);
        } catch (final IOException ignored) {
            // Treated as a failed checkpoint: fall back to full replay below.
        }
        if (result == null) {
            index.clear();
            for (final DataFile file : files) {
                CloseHelper.quietClose(file);
            }
            return false;
        }

        readFiles = files;
        nextFileId = maxId + 1;
        nextSequenceNumber = Math.max(meta.sequenceNumber, result.maxSequenceNumber + 1);
        loadStaleAccountingFromCatalog();
        return true;
    }

    /** Restores per-file stale accounting from the catalog, which is authoritative after a clean close. */
    private void loadStaleAccountingFromCatalog() {
        catalog.forEach((fileId, totalBytes, staleBytes) -> {
            if (staleBytes > 0) {
                staleBytesPerFile.put(fileId, (int) staleBytes);
                totalStaleBytes += staleBytes;
            }
        });
    }

    /** Authoritative recovery: replays every index and tombstone file to rebuild the index. */
    private void fullReplay() throws IOException {
        final RecordLocation scratch = new RecordLocation();
        long maxSequenceNumber = 0;
        int maxDataFileId = -1;

        for (final int fileId : directory.listIndexFileIds()) {
            maxDataFileId = Math.max(maxDataFileId, fileId);
            try (IndexFile indexFile = IndexFile.openForRead(directory.path(), fileId)) {
                final IndexFile.IndexFileIterator it = indexFile.iterator();
                while (it.next()) {
                    final int keySize = it.keySize();
                    final byte[] key = new byte[keySize];
                    it.copyKey(key);
                    final int recordSize = it.recordSize();
                    final long sequenceNumber = it.sequenceNumber();
                    final int valueSize = recordSize - HEADER - keySize;
                    final int valueOffset = it.recordOffset() + HEADER + keySize;
                    maxSequenceNumber = Math.max(maxSequenceNumber, sequenceNumber);

                    if (index.get(key, scratch)) {
                        if (scratch.sequenceNumber() < sequenceNumber) {
                            markStale(scratch.fileId(), HEADER + keySize + scratch.valueSize());
                            index.put(key, fileId, valueOffset, valueSize, sequenceNumber);
                        } else {
                            markStale(fileId, recordSize);
                        }
                    } else {
                        index.put(key, fileId, valueOffset, valueSize, sequenceNumber);
                    }
                }
            }
        }

        for (final int fileId : directory.listTombstoneFileIds()) {
            try (TombstoneFile tombstoneFile = TombstoneFile.openForRead(directory.path(), fileId)) {
                final TombstoneFile.TombstoneFileIterator it = tombstoneFile.iterator();
                while (it.next()) {
                    final int keySize = it.keySize();
                    final byte[] key = new byte[keySize];
                    it.copyKey(key);
                    final long sequenceNumber = it.sequenceNumber();
                    maxSequenceNumber = Math.max(maxSequenceNumber, sequenceNumber);
                    recordReplayFileMaxSequence(fileId, sequenceNumber);
                    if (index.get(key, scratch) && scratch.sequenceNumber() < sequenceNumber) {
                        markStale(scratch.fileId(), HEADER + keySize + scratch.valueSize());
                        index.remove(key);
                    }
                }
            }
        }

        nextSequenceNumber = maxSequenceNumber + 1;
        nextFileId = maxDataFileId + 1;

        final int[] dataFileIds = directory.listDataFileIds();
        int maxId = maxDataFileId;
        for (final int id : dataFileIds) {
            maxId = Math.max(maxId, id);
        }
        readFiles = new DataFile[maxId + 2];
        for (final int id : dataFileIds) {
            readFiles[id] = DataFile.openForRead(directory.path(), id);
        }
    }

    /** Rewrites the catalog to match the recovered truth, so a stale or corrupt catalog is reconciled. */
    private void rebuildCatalog() throws IOException {
        catalog.clear();
        snapshotCatalogLocked();
        catalog.flush();
    }

    /** Raises the recorded max sequence for {@code fileId} during single-threaded recovery. */
    private void recordReplayFileMaxSequence(final int fileId, final long sequenceNumber) {
        final long current = fileMaxSequence.get(fileId);
        if (current == UNKNOWN_SEQUENCE || sequenceNumber > current) {
            fileMaxSequence.put(fileId, sequenceNumber);
        }
    }

    /**
     * Populates the per-data-file max sequence from the recovered off-heap index, so the
     * incremental feed can skip data files after either recovery path. Each index entry is a
     * live record, so this yields the exact max live sequence per data file. Tombstone files
     * are not in the index: on a full replay their maxima are captured during the tombstone
     * scan; after a fast recovery they stay unknown and are conservatively always scanned.
     */
    private void rebuildDataFileMaxSequenceFromIndex() {
        index.forEach((key, keyLength, fileId, valueOffset, valueSize, sequenceNumber) ->
                recordReplayFileMaxSequence(fileId, sequenceNumber));
    }

    /**
     * Serializes the live index to a checkpoint for fast recovery on the next clean open.
     * Best-effort: a failure leaves no checkpoint, so the next open simply falls back to a
     * full replay. Never block close on it.
     */
    private void writeIndexCheckpoint() {
        if (!options.isIndexCheckpointEnabled()) {
            return;
        }
        try {
            IndexCheckpoint.write(directory.path(), index, nextSequenceNumber);
        } catch (final IOException ignored) {
            // Non-fatal: a missing checkpoint just forces full replay on the next open.
        }
    }

    /** Writes a current descriptor for every open data file into the catalog (no fsync). */
    private void snapshotCatalogLocked() throws IOException {
        final DataFile[] files = readFiles;
        for (int id = 0; id < files.length; id++) {
            if (files[id] != null) {
                catalog.upsert(id, files[id].writeOffset(), staleBytesPerFile.get(id));
            }
        }
    }

    private void startHeartbeat() {
        if (markFile == null) {
            return;
        }
        final long intervalMs = Math.max(1, options.getMarkFileTimeoutMs() / 10);
        final Agent agent = new Agent() {
            @Override
            public int doWork() {
                markFile.updateHeartbeat();
                return 0;
            }

            @Override
            public String roleName() {
                return "halo-heartbeat";
            }
        };
        final ErrorHandler errorHandler = Throwable::printStackTrace;
        heartbeatRunner = new AgentRunner(new SleepingMillisIdleStrategy(intervalMs), errorHandler, null, agent);
        AgentRunner.startOnThread(heartbeatRunner);
    }

    private void startCompaction() {
        if (!options.isCompactionEnabled()) {
            return;
        }
        final RateLimiter rateLimiter = new RateLimiter(options.getCompactionJobRate());
        final CompactionAgent agent = new CompactionAgent(this, rateLimiter);
        final ErrorHandler errorHandler = Throwable::printStackTrace;
        compactionRunner = new AgentRunner(new BackoffIdleStrategy(), errorHandler, null, agent);
        AgentRunner.startOnThread(compactionRunner);
    }

    private void migrateRecord(
            final DataFile.RecordIterator source,
            final UnsafeBuffer buffer,
            final int keyOffset,
            final int keySize,
            final long sequenceNumber)
            throws IOException {
        final int recordLength = source.recordLength();
        if (compactionWriteFile == null || !compactionWriteFile.hasCapacityFor(recordLength)) {
            rollCompactionFile();
        }
        final int recordOffset = compactionWriteFile.appendRawRecord(buffer, source.recordOffset(), recordLength);
        compactionIndexFile.write(buffer, keyOffset, keySize, recordLength, recordOffset, sequenceNumber);
        compactionFileMaxSequence = Math.max(compactionFileMaxSequence, sequenceNumber);
        final int valueOffset = recordOffset + HEADER + keySize;
        final int valueSize = recordLength - HEADER - keySize;
        index.replace(
                buffer,
                keyOffset,
                keySize,
                sequenceNumber,
                compactionWriteFile.fileId(),
                valueOffset,
                valueSize,
                sequenceNumber);
    }

    private void retireFile(final int fileId, final DataFile source) throws IOException {
        unregisterReadFile(fileId);
        source.close();
        Files.deleteIfExists(directory.path().resolve(FileNames.dataFile(fileId)));
        Files.deleteIfExists(directory.path().resolve(FileNames.indexFile(fileId)));
        catalog.remove(fileId);
        writeLock.lock();
        try {
            final int removed = staleBytesPerFile.remove(fileId);
            totalStaleBytes -= removed;
            fileMaxSequence.remove(fileId);
        } finally {
            writeLock.unlock();
        }
    }

    private void openNewWriteFile() throws IOException {
        final int fileId = allocateFileId();
        currentWriteFile = DataFile.create(
                directory.path(),
                fileId,
                options.getMaxFileSize(),
                options.getFlushDataSizeBytes(),
                options.isSyncWrite(),
                options.getDataSyncLevel());
        currentIndexFile = IndexFile.create(
                directory.path(),
                fileId,
                options.getFlushDataSizeBytes(),
                options.isSyncWrite(),
                options.getCatalogSyncLevel());
        registerReadFile(fileId, currentWriteFile);
        catalog.upsert(fileId, 0, 0);
        currentWriteFileMaxSequence = 0;
    }

    private void rollWriteFile() throws IOException {
        currentWriteFile.flush();
        currentIndexFile.close();
        fileMaxSequence.put(currentWriteFile.fileId(), currentWriteFileMaxSequence);
        catalog.upsert(
                currentWriteFile.fileId(),
                currentWriteFile.writeOffset(),
                staleBytesPerFile.get(currentWriteFile.fileId()));
        openNewWriteFile();
    }

    private void rollCompactionFile() throws IOException {
        if (compactionIndexFile != null) {
            compactionIndexFile.close();
            writeLock.lock();
            try {
                fileMaxSequence.put(compactionWriteFile.fileId(), compactionFileMaxSequence);
            } finally {
                writeLock.unlock();
            }
            catalog.upsert(
                    compactionWriteFile.fileId(),
                    compactionWriteFile.writeOffset(),
                    staleBytesPerFile.get(compactionWriteFile.fileId()));
        }
        final int fileId = allocateFileId();
        compactionWriteFile = DataFile.create(
                directory.path(),
                fileId,
                options.getMaxFileSize(),
                options.getFlushDataSizeBytes(),
                options.isSyncWrite(),
                options.getDataSyncLevel());
        compactionIndexFile = IndexFile.create(
                directory.path(),
                fileId,
                options.getFlushDataSizeBytes(),
                options.isSyncWrite(),
                options.getCatalogSyncLevel());
        registerReadFile(fileId, compactionWriteFile);
        catalog.upsert(fileId, 0, 0);
        compactionFileMaxSequence = 0;
    }

    private void rollTombstoneFile() throws IOException {
        if (currentTombstoneFile != null) {
            fileMaxSequence.put(currentTombstoneFile.fileId(), currentTombstoneFileMaxSequence);
            currentTombstoneFile.close();
        }
        currentTombstoneFile = TombstoneFile.create(
                directory.path(),
                allocateFileId(),
                options.getMaxTombstoneFileSize(),
                options.getFlushDataSizeBytes(),
                options.isSyncWrite(),
                options.getCatalogSyncLevel());
        currentTombstoneFileMaxSequence = 0;
    }

    private int allocateFileId() {
        synchronized (fileMutex) {
            return nextFileId++;
        }
    }

    private void registerReadFile(final int fileId, final DataFile file) {
        synchronized (fileMutex) {
            DataFile[] files = readFiles;
            if (files == null || fileId >= files.length) {
                final DataFile[] grown = new DataFile[fileId + 2];
                if (files != null) {
                    System.arraycopy(files, 0, grown, 0, files.length);
                }
                files = grown;
            }
            files[fileId] = file;
            readFiles = files;
        }
    }

    private void unregisterReadFile(final int fileId) {
        synchronized (fileMutex) {
            final DataFile[] files = readFiles;
            if (fileId < files.length) {
                final DataFile[] copy = files.clone();
                copy[fileId] = null;
                readFiles = copy;
            }
        }
    }

    private void markStale(final int fileId, final int bytes) {
        staleBytesPerFile.put(fileId, staleBytesPerFile.get(fileId) + bytes);
        totalStaleBytes += bytes;
        maybeEnqueueForCompaction(fileId);
    }

    private void maybeEnqueueForCompaction(final int fileId) {
        if (currentWriteFile == null || fileId == currentWriteFile.fileId()) {
            return;
        }
        final DataFile[] files = readFiles;
        if (files == null || fileId >= files.length || files[fileId] == null) {
            return;
        }
        final int total = files[fileId].writeOffset();
        if (total <= 0) {
            return;
        }
        final double staleRatio = (double) staleBytesPerFile.get(fileId) / total;
        if (staleRatio >= options.getCompactionThresholdPerFile() && queuedFiles.add(fileId)) {
            enqueueBuffer.putInt(0, fileId);
            if (!compactionQueue.write(COMPACTION_MESSAGE, enqueueBuffer, 0, Integer.BYTES)) {
                queuedFiles.remove(fileId);
            }
        }
    }

    private boolean isUncompactable(final int fileId) {
        return (currentWriteFile != null && fileId == currentWriteFile.fileId())
                || (compactionWriteFile != null && fileId == compactionWriteFile.fileId());
    }

    private void onPolledFileId(
            final int msgTypeId, final MutableDirectBuffer buffer, final int offset, final int length) {
        polledFileId = buffer.getInt(offset);
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("Engine is closed");
        }
    }

    private static void requireValidKey(final byte[] key) {
        if (key.length < 1 || key.length > 255) {
            throw new IllegalArgumentException("Key size must be in [1, 255], was " + key.length);
        }
    }

    private static boolean isDatabaseFile(final String name) {
        return name.endsWith(FileNames.DATA_EXTENSION)
                || name.endsWith(FileNames.INDEX_EXTENSION)
                || name.endsWith(FileNames.TOMBSTONE_EXTENSION)
                || name.equals(FileNames.META_FILE)
                || name.equals(FileNames.CATALOG_FILE);
    }

    private static void linkOrCopy(final Path source, final Path target) throws IOException {
        try {
            Files.createLink(target, source);
        } catch (final UnsupportedOperationException | IOException ex) {
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteRecursively(final Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (final IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            });
        }
    }
}
