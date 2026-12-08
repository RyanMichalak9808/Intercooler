package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import com.ryanmichalak.intercooler.IntercoolerStats;
import com.ryanmichalak.intercooler.StoragePolicyManager;
import com.ryanmichalak.intercooler.PlayerProximity;
import com.ryanmichalak.intercooler.config.IntercoolerConfig;
import com.ryanmichalak.intercooler.minecraftapi.ChunkPosCompat;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;

import org.jetbrains.annotations.Nullable;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.zip.CRC32;

public class LinearRegionFile {

    /** Every LinearRegionFile that is currently open. Used for flush-on-save and the info command. */
    public static final Set<LinearRegionFile> ALL_OPEN =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    private static final long LINEAR_SIGNATURE  = 0xc3ff13183cca9d9aL;
    private static final byte LINEAR_VERSION    = 1;
    private static final int  REGION_DIM        = 32;
    private static final int  CHUNK_COUNT       = REGION_DIM * REGION_DIM; // 1024
    private static final int  INNER_HEADER_SIZE = CHUNK_COUNT * 8;         // 8192 bytes
    private static final int  MIN_CHUNK_WRITE_CAPACITY = 8192;
    private static final int  MAX_DIRECT_BUFFER_SLACK_BYTES = 8192;
    private static final long ACCESS_TIMESTAMP_UPDATE_INTERVAL_NS = 1_000_000_000L;
    private static final byte[] EMPTY_BYTES = new byte[0];

    // Outer file header layout (32 bytes total):
    //   0  –  7 : LINEAR_SIGNATURE  (long)
    //   8        : version           (byte)
    //   9  – 16 : newest timestamp  (long)
    //  17        : compression level (byte)
    //  18 – 19  : chunk count       (short)
    //  20 – 23  : compressed length (int)
    //  24 – 31  : CRC32 of compressed body as long (upper 32 bits = 0); 0 = no checksum

    // One CRC32 per thread — avoids allocating a new CRC32 on every flush/verify.
    private static final ThreadLocal<CRC32> TL_CRC32 = ThreadLocal.withInitial(CRC32::new);

    /**
     * Single-thread executor for backup writes.
     * Backups run at a higher compression level than live files, so write time is
     * significant — pushing them off the flush thread eliminates flush latency spikes.
     */
    private static volatile java.util.concurrent.ExecutorService backupExecutor = createBackupExecutor();

    // Reusable byte-array buffers per flush thread — dramatically reduces GC pressure
    // under heavy worldgen where flushes happen constantly.
    private static final ThreadLocal<byte[][]> TL_FLUSH_BUFS =
            ThreadLocal.withInitial(() -> new byte[2][]);

    // Reusable byte-array buffer per read thread for the *compressed* body read from disk.
    // Safe to pool because it is only ever used as decompression input and is never
    // retained after decompress() returns — true for every current caller (resident
    // region load, verifyOnDisk, and IdleRecompressor recompression).
    //
    // The DECOMPRESSED output is deliberately NOT pooled here: on the resident-load path
    // it becomes `loadedBody` and is retained for the region's entire cache lifetime, so a
    // shared thread-local buffer would let a later unrelated read on the same thread
    // silently overwrite an already-cached region's chunk data.
    private static final ThreadLocal<byte[][]> TL_READ_BUFS =
            ThreadLocal.withInitial(() -> new byte[1][]);

    // Throttle the disk-space syscall to at most once per minute per flush thread.
    private static final ThreadLocal<Long> TL_LAST_DISK_CHECK =
            ThreadLocal.withInitial(() -> 0L);

    // Rate-limits the proactive idle-resident-release scan below - independent of the
    // pressure-gated trim's own timer, so it can't be starved out by pressure-trim activity.
    private static final AtomicLong LAST_IDLE_RELEASE_NS = new AtomicLong(0L);
    private static final long IDLE_RELEASE_SCAN_INTERVAL_NS = 5_000_000_000L; // 5s

    private static volatile Long testStateNowNs;
    private static volatile Long testStateNowMs;

    // Read-write lock: multiple threads can read chunks concurrently; writes are exclusive.
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final java.util.concurrent.locks.ReentrantLock flushLock = new java.util.concurrent.locks.ReentrantLock();

    private final Path    path;
    private final Path    normalizedPath;
    private final Path    dimensionRoot;
    private final boolean dsync;

    public final int regionX;
    public final int regionZ;

    /**
     * Rewritten chunks live as standalone byte arrays here.
     * Chunks loaded from disk can instead stay as slices of {@link #loadedBody}
     * until they are modified, avoiding 1024 allocations and copies per load.
     */
    private final byte[][] chunkData    = new byte[CHUNK_COUNT][];
    private final int[]    chunkSizes   = new int[CHUNK_COUNT];
    private final int[]    chunkOffsets = new int[CHUNK_COUNT];
    private final int[]    timestamps   = new int[CHUNK_COUNT];

    // Running counters updated incrementally on every chunk write,
    // eliminating the O(1024) scans the original code did on every flush.
    private int  chunkCount      = 0;
    private long totalDataBytes  = 0L;
    private long newestTimestamp = 0L;

    // volatile so isDirty() is always fresh across threads without a lock.
    private volatile boolean dirty = false;
    private volatile boolean flushing = false;
    private volatile long materializedBytes = 0L;
    private volatile long lastAccessNs = stateNowNs();
    private volatile long lastMutationNs = lastAccessNs;
    private volatile long lastSuccessfulFlushNs = 0L;
    private volatile long backupCompletedAtMs = 0L;

    private boolean backedUp  = false;
    private boolean backupRefreshQueued = false;
    private long mutationVersion = 0L;
    private long changedBytesSinceBackup = 0L;
    private final BitSet changedChunksSinceBackup = new BitSet(CHUNK_COUNT);

    // volatile so the fast-path check in loadIfNeeded() is always fresh without a lock.
    private volatile boolean loaded = false;

    /**
     * Decompressed region body loaded from disk. Untouched chunks are served as
     * slices of this array via {@link ByteArrayInputStream#ByteArrayInputStream(byte[], int, int)}.
     */
    @Nullable
    private byte[] loadedBody;

    // ---- Intercooler encoded state (guarded by lock) ----
    /** Compressed hot frame for each chunk's CURRENT bytes, or null if it must be (re)compressed. */
    private final byte[][] frames = new byte[CHUNK_COUNT][];
    /** Chunks whose current bytes are exactly what the carried-over cold segment holds. */
    private final BitSet inSegment = new BitSet(CHUNK_COUNT);
    /** Bumped on every mutation of a chunk; guards frames computed outside the lock. */
    private final int[] chunkVersion = new int[CHUNK_COUNT];
    @Nullable private IcRegionCodec.Segment segment;
    @Nullable private IcDictionaries.Dict regionDict;
    private boolean regionDictFixed;

    public LinearRegionFile(Path path, boolean dsync) throws IOException {
        this.path  = path;
        this.normalizedPath = path.toAbsolutePath().normalize();
        Path storageFolder = this.normalizedPath.getParent();
        this.dimensionRoot = storageFolder != null ? storageFolder.getParent() : null;
        this.dsync = dsync;

        String[] parts = path.getFileName().toString().split("\\.");
        this.regionX = Integer.parseInt(parts[1]);
        this.regionZ = Integer.parseInt(parts[2]);

        // Do NOT load from disk here. The constructor is called from inside the
        // synchronized linearGetOrCreate(), so any disk I/O here would hold the
        // coarse RegionFileStorage lock for the entire load duration — serializing
        // all chunk I/O for the dimension. Loading happens lazily via loadIfNeeded().
        ALL_OPEN.add(this);
    }

    /**
     * Loads this region's chunk data from disk on first access.
     * Uses the region's own write lock (not the coarse RegionFileStorage lock),
     * so only threads accessing THIS region are serialized — other regions load
     * and serve chunks concurrently. The write lock is released before any caller
     * proceeds to do actual chunk reads (which use the read lock), so read
     * concurrency is fully preserved after the initial load completes.
     * The volatile {@link #loaded} flag is the fast-path: once true, this method
     * returns in nanoseconds without acquiring any lock.
     */
    private void loadIfNeeded() throws IOException {
        if (loaded) return; // volatile read — no lock needed for the negative case
        boolean becameLoaded = false;
        boolean reloadedFromDisk = false;
        lock.writeLock().lock();
        try {
            if (loaded) return; // double-check inside lock
            if (Files.exists(path)) {
                boolean ok = tryLoadOrRecover();
                if (!ok) {
                    IntercoolerRuntime.LOGGER.error(
                            "[Intercooler] r.{}.{}.linear could not be recovered. " +
                                    "The region will be regenerated by Minecraft.", regionX, regionZ);
                } else {
                    Path bak = bakPath();
                    backedUp = Files.exists(bak);
                    backupCompletedAtMs = backedUp ? backupLastModifiedMs(bak) : 0L;
                }
                reloadedFromDisk = ok;
            }
            // Mark loaded regardless of whether the file existed — an absent file
            // means a brand-new region; we start empty and dirty=false.
            loaded = true;
            becameLoaded = true;
        } finally {
            lock.writeLock().unlock();
        }
        if (becameLoaded) {
            if (reloadedFromDisk) {
                IntercoolerStats.recordResidentReload();
                StoragePolicyManager.recordResidentReload(normalizedPath);
            }
            markAccessed();
            trimResidentDataCache(this);
        }
    }

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    private static int indexOf(ChunkPos pos) {
        return pos.getRegionLocalX() + pos.getRegionLocalZ() * REGION_DIM;
    }

    private static java.util.concurrent.ExecutorService createBackupExecutor() {
        return java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "intercooler-backup");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY + 1);
            return t;
        });
    }

    private static synchronized java.util.concurrent.ExecutorService getBackupExecutor() {
        if (backupExecutor == null || backupExecutor.isShutdown() || backupExecutor.isTerminated()) {
            backupExecutor = createBackupExecutor();
        }
        return backupExecutor;
    }

    static synchronized void setTestStateClock(Long nowNs, Long nowMs) {
        testStateNowNs = nowNs;
        testStateNowMs = nowMs;
    }

    private void markAccessed() {
        long now = stateNowNs();
        if (now - lastAccessNs >= ACCESS_TIMESTAMP_UPDATE_INTERVAL_NS) {
            lastAccessNs = now;
        }
    }

    private void markDirtyNow() {
        dirty = true;
        lastMutationNs = stateNowNs();
        mutationVersion++;
    }

    private void noteBackupChange(int idx, int oldLen, int newLen) {
        frames[idx] = null;
        inSegment.clear(idx);
        chunkVersion[idx]++;
        changedChunksSinceBackup.set(idx);
        long changedBytes = Math.max(oldLen, newLen);
        if (changedBytes <= 0L) return;
        if (changedBytesSinceBackup >= Long.MAX_VALUE - changedBytes) {
            changedBytesSinceBackup = Long.MAX_VALUE;
        } else {
            changedBytesSinceBackup += changedBytes;
        }
    }

    private static long backupLastModifiedMs(Path bak) {
        try {
            return Files.getLastModifiedTime(bak).toMillis();
        } catch (IOException ignored) {
            return 0L;
        }
    }

    private void completeBackupTask(long scheduledMutationVersion) {
        long completedAtMs = stateNowMs();
        lock.writeLock().lock();
        try {
            backedUp = true;
            backupCompletedAtMs = completedAtMs;
            backupRefreshQueued = false;
            if (mutationVersion == scheduledMutationVersion) {
                changedChunksSinceBackup.clear();
                changedBytesSinceBackup = 0L;
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void clearBackupRefreshQueued() {
        lock.writeLock().lock();
        try {
            backupRefreshQueued = false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Clears the Intercooler encoded state. Caller holds the write lock. */
    private void resetEncodedState() {
        Arrays.fill(frames, null);
        inSegment.clear();
        segment = null;
        regionDict = null;
        regionDictFixed = false;
        for (int i = 0; i < CHUNK_COUNT; i++) chunkVersion[i]++;
    }

    private int chunkLength(int idx) {
        return chunkSizes[idx];
    }

    private boolean chunkPresent(int idx) {
        return chunkLength(idx) > 0;
    }

    private long residentBytesEstimate() {
        if (!loaded) return 0L;
        byte[] body = loadedBody;
        return (body != null ? body.length : 0L) + materializedBytes;
    }

    private boolean isResidentTrimCandidate() {
        return StoragePolicyManager.shouldTrimResidentRegion(
                normalizedPath,
                loaded,
                dirty,
                flushing,
                IntercoolerRuntime.isPinnedNormalized(normalizedPath),
                lastAccessNs,
                stateNowNs()
        );
    }

    public long releaseResidentDataIfPossible() {
        return releaseResidentData(false);
    }

    /**
     * Called (under the region's {@link RegionFileGuard} lock) after the cold
     * recompressor replaced this region's file. A clean cached copy still holds the
     * old hot frames and no cold segment, so its next flush would quietly turn the
     * whole region hot again. Dropping it makes the next access load the new file.
     * Pinned regions are dropped too: they are simply reloaded on their next use.
     */
    static void forgetCachedCopyAfterRewrite(Path normalized) {
        for (LinearRegionFile r : ALL_OPEN) {
            if (r.normalizedPath.equals(normalized)) r.releaseResidentData(true);
        }
    }

    private long releaseResidentData(boolean ignorePin) {
        lock.writeLock().lock();
        try {
            if (!loaded || dirty || flushing) return 0L;
            if (!ignorePin && IntercoolerRuntime.isPinnedNormalized(normalizedPath)) return 0L;
            long freed = residentBytesEstimate();
            resetEncodedState();
            Arrays.fill(chunkData, null);
            Arrays.fill(chunkSizes, 0);
            Arrays.fill(chunkOffsets, 0);
            Arrays.fill(timestamps, 0);
            loadedBody = null;
            chunkCount = 0;
            totalDataBytes = 0L;
            newestTimestamp = 0L;
            materializedBytes = 0L;
            loaded = false;
            IntercoolerStats.recordResidentEviction();
            StoragePolicyManager.recordResidentEviction(normalizedPath, freed);
            return freed;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Proactively releases resident chunk data from any clean, idle, unpinned region,
     * independent of overall heap/resident-byte pressure. The pressure-gated pass below
     * only ever runs once total resident memory is ALREADY high (and stops as soon as it
     * dips back under target), so a region that's been idle and clean for a while can
     * otherwise sit fully resident for minutes just because the aggregate cache never
     * happened to cross the pressure threshold. Vanilla Anvil never retains this kind of
     * data at all once a chunk is saved; this keeps Intercooler's baseline footprint
     * closer to that instead of only reacting once already under strain.
     *
     * Rate-limited to its own cadence since trimResidentDataCache() is called very often
     * (every chunk read/write) and a full ALL_OPEN scan every single call would add real
     * overhead under heavy load.
     */
    private static void releaseIdleResidentDataProactively(@Nullable LinearRegionFile keep) {
        long nowNs = stateNowNs();
        long lastScanNs = LAST_IDLE_RELEASE_NS.get();
        if (nowNs - lastScanNs < IDLE_RELEASE_SCAN_INTERVAL_NS) return;
        if (!LAST_IDLE_RELEASE_NS.compareAndSet(lastScanNs, nowNs)) return;

        int releasedRegions = 0;
        long releasedBytes = 0L;
        for (LinearRegionFile region : ALL_OPEN) {
            if (region == keep || !region.isResidentTrimCandidate()) continue;
            long freed = region.releaseResidentDataIfPossible();
            if (freed <= 0L) continue;
            releasedRegions++;
            releasedBytes += freed;
        }
        if (releasedRegions > 0 || releasedBytes > 0L) {
            StoragePolicyManager.recordResidentTrim(releasedRegions, releasedBytes);
        }
    }

    private static void trimResidentDataCache(@Nullable LinearRegionFile keep) {
        releaseIdleResidentDataProactively(keep);

        long nowNs = stateNowNs();
        // Retained heap, not raw used heap: young garbage (G1) or not-yet-collected garbage
        // (ZGC/Shenandoah) would otherwise read as pressure and evict regions for nothing.
        long heapHeadroom = com.ryanmichalak.intercooler.HeapGauge.headroom();
        boolean heapPressure = heapHeadroom < StoragePolicyManager.minHeapHeadroomBytes();

        long residentBytes = 0L;
        List<LinearRegionFile> candidates = new ArrayList<>();
        for (LinearRegionFile region : ALL_OPEN) {
            residentBytes += region.residentBytesEstimate();
            if (region != keep && region.isResidentTrimCandidate()) {
                candidates.add(region);
            }
        }
        if (!StoragePolicyManager.shouldStartResidentTrim(residentBytes, heapHeadroom, nowNs)) return;

        java.util.Map<LinearRegionFile, Double> priorities = new IdentityHashMap<>();
        for (LinearRegionFile candidate : candidates) {
            priorities.put(candidate,
                    StoragePolicyManager.residentTrimPriority(
                            candidate.normalizedPath,
                            candidate.lastAccessNs,
                            candidate.residentBytesEstimate(),
                            nowNs)
                            * PlayerProximity.trimFactor(candidate.dimensionRoot, candidate.regionX, candidate.regionZ));
        }
        candidates.sort(Comparator.comparingDouble((LinearRegionFile region) -> priorities.get(region)).reversed());
        int trimLimit = Math.max(0, candidates.size() - StoragePolicyManager.residentTrimHotSet());
        int trimmedRegions = 0;
        long trimmedBytes = 0L;
        for (int i = 0; i < trimLimit; i++) {
            LinearRegionFile candidate = candidates.get(i);
            if (!heapPressure && residentBytes <= StoragePolicyManager.residentTargetBytes()) break;
            long freed = candidate.releaseResidentDataIfPossible();
            if (freed <= 0L) continue;
            residentBytes -= freed;
            trimmedRegions++;
            trimmedBytes += freed;
        }
        if (trimmedRegions > 0 || trimmedBytes > 0L) {
            StoragePolicyManager.recordResidentTrim(trimmedRegions, trimmedBytes);
        }
    }

    public long lastMutationTimeNs() {
        return lastMutationNs;
    }

    public long lastSuccessfulFlushTimeNs() {
        return lastSuccessfulFlushNs;
    }

    public MaintenanceDebtSnapshot maintenanceDebtSnapshot(long nowNs) {
        lock.readLock().lock();
        try {
            double dirtyDebt = dirty
                    ? StoragePolicyManager.dirtyDebtScore(Math.max(0L, nowNs - lastMutationNs))
                    : 0.0D;
            double backupDebt = IntercoolerConfig.isBackupEnabled() ? StoragePolicyManager.backupDebtScore(
                    changedChunksSinceBackup.cardinality(),
                    changedBytesSinceBackup,
                    backedUp,
                    backupRefreshQueued)
            : 0.0D;
            return new MaintenanceDebtSnapshot(dirtyDebt, backupDebt);
        } finally {
            lock.readLock().unlock();
        }
    }

    public int storedChunkBytes(int localIndex) throws IOException {
        if (localIndex < 0 || localIndex >= CHUNK_COUNT) {
            throw new IllegalArgumentException("local chunk index out of range: " + localIndex);
        }
        loadIfNeeded();
        lock.readLock().lock();
        try {
            return chunkLength(localIndex);
        } finally {
            lock.readLock().unlock();
        }
    }

    public long estimateFileSizeAfterRemoving(BitSet localChunkBits) throws IOException {
        loadIfNeeded();
        markAccessed();

        final byte[][] dataSnap;
        final int[] sizeSnap;
        final int[] offsetSnap;
        final int[] tsSnap;
        final int countSnapStart;
        final long totalBytesSnapStart;
        final byte[] bodySnap;

        lock.readLock().lock();
        try {
            dataSnap = chunkData.clone();
            sizeSnap = chunkSizes.clone();
            offsetSnap = chunkOffsets.clone();
            tsSnap = timestamps.clone();
            countSnapStart = chunkCount;
            totalBytesSnapStart = totalDataBytes;
            bodySnap = loadedBody;
        } finally {
            lock.readLock().unlock();
        }

        int countSnap = countSnapStart;
        long totalBytesSnap = totalBytesSnapStart;
        for (int idx = localChunkBits.nextSetBit(0); idx >= 0; idx = localChunkBits.nextSetBit(idx + 1)) {
            int oldLen = sizeSnap[idx];
            if (oldLen <= 0) continue;
            dataSnap[idx] = null;
            sizeSnap[idx] = 0;
            offsetSnap[idx] = 0;
            tsSnap[idx] = 0;
            countSnap--;
            totalBytesSnap -= oldLen;
        }

        return estimateSerializedFileSize(dataSnap, sizeSnap, offsetSnap, tsSnap, bodySnap, countSnap, totalBytesSnap);
    }

    public boolean canEvictFromCache() {
        return !dirty && !flushing;
    }

    public boolean accessedWithin(long windowNs) {
        return stateNowNs() - lastAccessNs < windowNs;
    }

    public boolean hasChunk(ChunkPos pos) {
        try {
            loadIfNeeded();
        } catch (IOException e) {
            IntercoolerRuntime.LOGGER.error("[Intercooler] Failed to load region in hasChunk for {}: {}",
                    pos, e.getMessage());
            return false;
        }
        markAccessed();
        lock.readLock().lock();
        try {
            return chunkPresent(indexOf(pos));
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Removes a chunk entry from this region.
     * Called when c2me's direct delete path invokes RegionFile.clear(ChunkPos).
     */
    public void clearChunk(ChunkPos pos) {
        boolean changed = false;
        try {
            loadIfNeeded();
        } catch (IOException e) {
            IntercoolerRuntime.LOGGER.error("[Intercooler] Failed to load region in clearChunk for {}: {}",
                    pos, e.getMessage());
            return;
        }
        markAccessed();
        lock.writeLock().lock();
        try {
            int idx = indexOf(pos);
            int oldLen = chunkLength(idx);
            byte[] oldDirect = chunkData[idx];
            int oldDirectLen = oldDirect != null ? oldDirect.length : 0;
            if (oldLen > 0) {
                chunkData[idx] = null;
                chunkSizes[idx] = 0;
                chunkOffsets[idx] = 0;
                timestamps[idx] = 0;
                chunkCount--;
                totalDataBytes -= oldLen;
                materializedBytes -= oldDirectLen;
                noteBackupChange(idx, oldLen, 0);
                markDirtyNow();
                changed = true;
            }
        } finally {
            lock.writeLock().unlock();
        }
        if (changed) {
            StoragePolicyManager.recordChunkWriteNormalized(normalizedPath, 0);
        }
    }

    /**
     * Removes multiple chunk entries from this region under one write lock.
     *
     * @return number of chunks deleted, or -1 if the region became unstable before the lock was acquired.
     */
    public int clearChunksIfUnchanged(BitSet localChunkBits, long maxMutationTimeNs) throws IOException {
        if (localChunkBits.isEmpty()) return 0;

        loadIfNeeded();
        markAccessed();
        lock.writeLock().lock();
        try {
            if (flushing || lastMutationNs > maxMutationTimeNs) {
                return -1;
            }

            int cleared = 0;
            for (int idx = localChunkBits.nextSetBit(0); idx >= 0; idx = localChunkBits.nextSetBit(idx + 1)) {
                int oldLen = chunkLength(idx);
                byte[] oldDirect = chunkData[idx];
                int oldDirectLen = oldDirect != null ? oldDirect.length : 0;
                if (oldLen <= 0) continue;

                chunkData[idx] = null;
                chunkSizes[idx] = 0;
                chunkOffsets[idx] = 0;
                timestamps[idx] = 0;
                chunkCount--;
                totalDataBytes -= oldLen;
                materializedBytes -= oldDirectLen;
                noteBackupChange(idx, oldLen, 0);
                cleared++;
            }

            if (cleared > 0) {
                markDirtyNow();
            }
            if (cleared > 0) {
                StoragePolicyManager.recordChunkWriteNormalized(normalizedPath, 0);
            }
            return cleared;
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Nullable
    public DataInputStream read(ChunkPos pos) throws IOException {
        loadIfNeeded(); // outside read lock — loadIfNeeded uses write lock internally
        markAccessed();
        boolean statsEnabled = IntercoolerStats.isEnabled();
        DataInputStream dis = null;
        lock.readLock().lock();
        try {
            int idx = indexOf(pos);
            byte[] direct = chunkData[idx];
            int len = chunkSizes[idx];
            if (len == 0) return null;
            long t = statsEnabled ? System.nanoTime() : 0L;
            ByteArrayInputStream in;
            if (direct != null) {
                in = new ByteArrayInputStream(direct, 0, len);
            } else {
                byte[] body = loadedBody;
                if (body == null) return null;
                in = new ByteArrayInputStream(body, chunkOffsets[idx], len);
            }
            dis = new DataInputStream(in);
            if (statsEnabled) {
                IntercoolerStats.recordChunkRead(System.nanoTime() - t);
            }
        } finally {
            lock.readLock().unlock();
        }
        StoragePolicyManager.recordChunkReadNormalized(normalizedPath);
        return dis;
    }

    /**
     * Returns a DataOutputStream that commits chunk data into this region when closed.
     * NBT serialisation happens entirely outside any lock; the write lock is taken
     * only for the brief pointer-swap at the end of close().
     */
    public DataOutputStream write(ChunkPos pos) throws IOException {
        final int idx = indexOf(pos);
        int hint = Math.max(chunkLength(idx), MIN_CHUNK_WRITE_CAPACITY);
        return new DataOutputStream(openChunkBytesOutputStream(pos, hint));
    }

    OutputStream openChunkBytesOutputStream(ChunkPos pos, int hint) throws IOException {
        // Load existing chunks before writing so we don't lose data in other slots.
        // This must happen before creating the output stream so that if loading
        // fails we throw immediately rather than silently losing the write.
        loadIfNeeded();
        markAccessed();
        return new ChunkWriteOutputStream(this, indexOf(pos), Math.max(hint, MIN_CHUNK_WRITE_CAPACITY));
    }

    void writeChunkBytes(ChunkPos pos, byte[] data, int length) throws IOException {
        loadIfNeeded();
        markAccessed();
        commitChunkBytes(indexOf(pos), data, length);
    }

    /**
     * Flushes this region to disk if dirty.
     *
     * The data snapshot is taken under the write lock, the lock is released, and
     * the heavy compression + I/O work proceeds lock-free.  This lets concurrent
     * chunk reads and writes continue while a flush is in progress.
     */
    public void flush() throws IOException {
        flush(true);
    }

    public void flush(boolean allowBackup) throws IOException {
        flush(allowBackup, null);
    }

    /**
     * Same as {@link #flush(boolean)}, but lets the caller force a specific
     * zstd level for this one flush instead of using
     * {@link IntercoolerRuntime#currentLiveCompressionLevel()} (the adaptive
     * policy level normal live writes use). Pass {@code null} for normal
     * behavior. Used by {@code /intercooler save-all <level>}.
     */
    public void flush(boolean allowBackup, Integer compressionLevelOverride) throws IOException {
        if (!dirty) return; // fast volatile read before acquiring any lock
        // One flush per region at a time: two overlapping flushes could rename
        // their files in the wrong order and leave an older snapshot on disk.
        flushLock.lock();
        try {
            flushLocked(allowBackup, compressionLevelOverride);
        } finally {
            flushLock.unlock();
        }
    }

    private void flushLocked(boolean allowBackup, Integer compressionLevelOverride) throws IOException {
        if (!dirty) return;

        final long snapshotStartNs = System.nanoTime();
        final byte[][] dataSnap;
        final int[]    sizeSnap;
        final int[]    offsetSnap;
        final int[]    tsSnap;
        final long     newestTsSnap;
        final int      countSnap;
        final long     totalBytesSnap;
        final byte[]   bodySnap;
        final HotSnapshot hotSnap;

        lock.writeLock().lock();
        try {
            if (!dirty) return; // double-check after lock
            dataSnap = chunkData.clone();
            sizeSnap = chunkSizes.clone();
            offsetSnap = chunkOffsets.clone();
            tsSnap = timestamps.clone();
            newestTsSnap = newestTimestamp;
            countSnap = chunkCount;
            totalBytesSnap = totalDataBytes;
            bodySnap = loadedBody;
            if (!regionDictFixed) {
                regionDict = IcDictionaries.forNewFrames();
                regionDictFixed = true;
            }
            hotSnap = new HotSnapshot(frames.clone(), (BitSet) inSegment.clone(), segment, regionDict,
                    chunkVersion.clone());
            flushing = true;
            dirty = false;
        } finally {
            lock.writeLock().unlock();
        }

        try {
            boolean ioOk = false;
            try {
                long snapshotNs = System.nanoTime() - snapshotStartNs;
                try {
                    writeToDisk(dataSnap, sizeSnap, offsetSnap, tsSnap, bodySnap,
                            newestTsSnap, countSnap, totalBytesSnap, snapshotNs, compressionLevelOverride, hotSnap);
                } finally {
                    adoptFrames(hotSnap);
                }
                ioOk = true;
                lastSuccessfulFlushNs = stateNowNs();
            } finally {
                if (!ioOk) {
                    lock.writeLock().lock();
                    try { dirty = true; } finally { lock.writeLock().unlock(); }
                }
            }

            if (allowBackup && DHPregenMonitor.isBackupEnabled()) {
                final boolean shouldCreateBackup;
                final boolean shouldRefreshBackup;
                final int changedChunkCount;
                final long changedBytes;
                final long scheduledMutationVersion;
                long nowNs = stateNowNs();
                lock.writeLock().lock();
                try {
                    shouldCreateBackup = !backedUp;
                    changedChunkCount = changedChunksSinceBackup.cardinality();
                    changedBytes = changedBytesSinceBackup;
                    boolean normalRefreshDue = !shouldCreateBackup
                            && StoragePolicyManager.shouldRefreshBackup(
                            backedUp,
                            backupRefreshQueued,
                            changedChunkCount,
                            changedBytes,
                            backupCompletedAtMs,
                            lastMutationNs,
                            nowNs
                    );
                    boolean algorithmMismatch = !shouldCreateBackup
                            && !backupRefreshQueued
                            && backupAlgorithmMismatchesConfig(bakPath());
                    shouldRefreshBackup = normalRefreshDue || algorithmMismatch;
                    scheduledMutationVersion = mutationVersion;
                    if (shouldRefreshBackup) {
                        backupRefreshQueued = true;
                    }
                } finally {
                    lock.writeLock().unlock();
                }

                if (shouldCreateBackup) createBackupIfAbsent(scheduledMutationVersion);
                if (shouldRefreshBackup) refreshBackup(scheduledMutationVersion, changedChunkCount, changedBytes);
            }
        } finally {
            flushing = false;
        }
        trimResidentDataCache(this);
    }

    public void close() throws IOException {
        ALL_OPEN.remove(this);
        flush();
    }

    /** What a hot flush needs besides the raw chunk bytes. Arrays are private copies. */
    private record HotSnapshot(byte[][] frames, BitSet inSegment, @Nullable IcRegionCodec.Segment segment,
                               @Nullable IcDictionaries.Dict dict, int[] versions) {}

    /** Keeps frames compressed during a flush, unless the chunk changed meanwhile. */
    private void adoptFrames(HotSnapshot snap) {
        lock.writeLock().lock();
        try {
            if (snap.segment() != null && snap.inSegment().isEmpty() && segment == snap.segment()) {
                // The flush dropped the cold segment; every live chunk now has a frame on disk.
                segment = null;
                inSegment.clear();
            }
            for (int i = 0; i < CHUNK_COUNT; i++) {
                byte[] f = snap.frames()[i];
                if (f != null && frames[i] == null && chunkVersion[i] == snap.versions()[i]
                        && regionDict == snap.dict()) {
                    frames[i] = f;
                }
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Releases all chunk byte arrays so the GC can reclaim the NBT payload.
     *
     * <b>Call only after the region has been flushed to disk and evicted from
     * {@code linearCache}</b> — i.e. from {@link com.ryanmichalak.intercooler.IntercoolerRuntime#submitFlush}
     * after the flush task completes.  Calling this on a live cache entry would
     * cause NPEs on the next read of any chunk in the region.
     *
     * During DH pregen the cache is kept at 8 entries, so regions are evicted
     * and flushed frequently.  Without this call each flushed region's ~8 MB of
     * NBT data would sit in old-gen until the next full GC — enough to trigger
     * multi-second GC pauses that the watchdog mistakes for a server hang.
     */
    public void releaseChunkData() {
        lock.writeLock().lock();
        try {
            resetEncodedState();
            Arrays.fill(chunkData, null);
            Arrays.fill(chunkSizes, 0);
            Arrays.fill(chunkOffsets, 0);
            Arrays.fill(timestamps, 0);
            loadedBody = null;
            chunkCount     = 0;
            totalDataBytes = 0L;
            newestTimestamp = 0L;
            materializedBytes = 0L;
            loaded = false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** O(1) — backed by a running counter. */
    public long estimateRamBytes() {
        return totalDataBytes;
    }

    public Path    getPath()           { return path; }
    public Path    getNormalizedPath() { return normalizedPath; }
    public boolean isDirty()           { return dirty; }
    public boolean isFlushing()        { return flushing; }

    public record MaintenanceDebtSnapshot(double dirtyDebt, double backupDebt) {
    }

    @Override
    public String toString() {
        return "LinearRegionFile{r." + regionX + "." + regionZ + ", dirty=" + dirty + "}";
    }

    // -------------------------------------------------------------------------
    // Corruption recovery
    // -------------------------------------------------------------------------

    private boolean tryLoadOrRecover() {
        try {
            loadFromDisk(path);
            return true;
        } catch (IOException primaryEx) {
            IntercoolerRuntime.LOGGER.error(
                    "[Intercooler] Failed to load {}: {}", path.getFileName(), primaryEx.getMessage());
        }

        // ── Quarantine the corrupt file ───────────────────────────────────────
        // Include a timestamp so multiple corruptions of the same region don't
        // overwrite each other in the quarantine folder.
        String timestamp = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path quarantineDir  = path.getParent().resolve("corrupted");
        String corruptName  = "r." + regionX + "." + regionZ
                + "-" + timestamp + ".corrupt.linear";
        Path quarantinePath = quarantineDir.resolve(corruptName);

        try {
            Files.createDirectories(quarantineDir);
            Files.move(path, quarantinePath, StandardCopyOption.REPLACE_EXISTING);
            IntercoolerRuntime.LOGGER.error(
                    "[Intercooler] Quarantined corrupt file -> corrupted/{} " +
                            "(keep this for debugging, it is safe to delete)", corruptName);
        } catch (IOException moveEx) {
            IntercoolerRuntime.LOGGER.error(
                    "[Intercooler] Could not quarantine {}: {}",
                    path.getFileName(), moveEx.getMessage());
        }

        // ── Try backup ────────────────────────────────────────────────────────
        Path bak = bakPath();
        if (Files.exists(bak)) {
            try {
                loadFromDisk(bak);
                IntercoolerRuntime.LOGGER.warn(
                        "[Intercooler] Recovered r.{}.{}.linear from backup (.bak). " +
                                "Chunks modified since the last backup will be regenerated.",
                        regionX, regionZ);
                dirty = true;
                return true;
            } catch (IOException bakEx) {
                IntercoolerRuntime.LOGGER.error(
                        "[Intercooler] Backup is also corrupt: {}", bakEx.getMessage());
                // Quarantine the bad backup too so it doesn't cause confusion.
                String bakCorruptName = "r." + regionX + "." + regionZ
                        + "-" + timestamp + "-backup.corrupt.linear";
                try {
                    Files.move(bak, quarantineDir.resolve(bakCorruptName),
                            StandardCopyOption.REPLACE_EXISTING);
                    IntercoolerRuntime.LOGGER.error(
                            "[Intercooler] Quarantined corrupt backup -> corrupted/{}",
                            bakCorruptName);
                } catch (IOException ignored) {}
            }
        } else {
            IntercoolerRuntime.LOGGER.error(
                    "[Intercooler] No backup found for r.{}.{}.linear. " +
                            "Enable backupEnabled=true in intercooler-server.toml to protect against this.",
                    regionX, regionZ);
        }

        return false;
    }

    // -------------------------------------------------------------------------
    // Disk I/O
    // -------------------------------------------------------------------------

    private void loadFromDisk(Path src) throws IOException {
        long startNs = System.nanoTime();
        EncodedLinearFile encoded = readEncodedLinearFile(src);
        long readNs = System.nanoTime() - startNs;

        LoadValidationResult loaded = loadValidatedEncodedLinearFile(src, encoded);
        long verifyNs = loaded.verifyNs;
        long decompressNs = loaded.decompressNs;
        long parseNs = loaded.parseNs;

        long elapsedNs = System.nanoTime() - startNs;
        long elapsedMs = elapsedNs / 1_000_000L;
        IntercoolerStats.recordRegionLoad(elapsedNs, readNs, verifyNs, decompressNs, parseNs);
        int  threshold = IntercoolerConfig.getSlowIoThresholdMs();
        if (threshold >= 0 && elapsedMs > threshold) {
            String compressorLabel = "unknown";
            int levelOrQuality = -1;
            try {
                CompressionAlgorithm.Encoded algo = CompressionAlgorithm.decode(encoded.compressionLevel & 0xFF);
                compressorLabel = algo.algorithm() == CompressionAlgorithm.Algorithm.BROTLI ? "brotli" : "zstd";
                levelOrQuality = algo.levelOrQuality();
            } catch (IllegalArgumentException ignored) {
                // corrupt/unrecognized byte - leave as "unknown", not worth failing the warning over
            }
            double throughputMBs = decompressNs > 0
                    ? (loaded.decompressedSize / (1024.0 * 1024.0)) / (decompressNs / 1_000_000_000.0)
                    : 0.0;
            IntercoolerRuntime.LOGGER.warn(
                    "[Intercooler] Slow region load: {} took {}ms (threshold {}ms).\n" +
                            "chunks={} input={}KB output={}KB compressor={} level={} throughput={}MB/s\n" +
                            "timing: read={}ms verify={}ms decompress={}ms parse={}ms\n" +
                            "{}",
                    src.getFileName(), elapsedMs, threshold,
                    encoded.chunkCount, encoded.compressedBodyLength / 1024L, loaded.decompressedSize / 1024L,
                    compressorLabel, levelOrQuality,
                    String.format(java.util.Locale.ROOT, "%.2f", throughputMBs),
                    readNs / 1_000_000L, verifyNs / 1_000_000L, decompressNs / 1_000_000L, parseNs / 1_000_000L,
                    diagnosticContext());
        } else {
            IntercoolerRuntime.LOGGER.debug("[Intercooler] Loaded {} in {}ms.", src.getFileName(), elapsedMs);
        }
    }

    /**
     * Serializes and atomically writes a data snapshot to disk.
     * Called from flush() after the lock has been released.
     */
    private void writeToDisk(byte[][] dataSnap, int[] sizeSnap, int[] offsetSnap,
                             int[] tsSnap, @Nullable byte[] bodySnap,
                             long newestTsSnap, int countSnap, long totalBytesSnap,
                             long snapshotNs, @Nullable Integer compressionLevelOverride,
                             HotSnapshot hot)
            throws IOException {

        Files.createDirectories(path.getParent());

        int warnGb = IntercoolerConfig.getDiskSpaceWarnGb();
        if (warnGb >= 0) {
            long nowMs = stateNowMs();
            if (nowMs - TL_LAST_DISK_CHECK.get() > 60_000L) {
                TL_LAST_DISK_CHECK.set(nowMs);
                try {
                    long freeBytes = Files.getFileStore(path.getParent()).getUsableSpace();
                    if (freeBytes < (long) warnGb * 1024L * 1024L * 1024L) {
                        IntercoolerRuntime.LOGGER.warn(
                                "[Intercooler] Low disk space: {} GB free (threshold {} GB). " +
                                        "A full disk during a region save can cause corruption!",
                                String.format("%.2f", freeBytes / (1024.0 * 1024.0 * 1024.0)), warnGb);
                    }
                } catch (IOException e) {
                    IntercoolerRuntime.LOGGER.warn("[Intercooler] Could not check disk space: {}", e.getMessage());
                }
            }
        }

        long startNs = System.nanoTime();
        int compressionLevel = compressionLevelOverride != null
                ? compressionLevelOverride
                : IntercoolerRuntime.currentLiveCompressionLevel();

        int totalBytes = (int) totalBytesSnap;
        int bodySize   = INNER_HEADER_SIZE + totalBytes;
        long buildNs = 0L;

        // Intercooler hot encode: only chunks without a cached frame are
        // compressed (each on its own), the cold segment is copied as is.
        long compressStartNs = System.nanoTime();
        final byte[] bodyRef = bodySnap;
        byte[] payload = IcRegionCodec.encodeHot(sizeSnap, tsSnap, new IcRegionCodec.ChunkBytes() {
            @Override public byte[] array(int idx) { return dataSnap[idx] != null ? dataSnap[idx] : bodyRef; }
            @Override public int offset(int idx) { return dataSnap[idx] != null ? 0 : offsetSnap[idx]; }
        }, hot.frames(), hot.inSegment(), hot.segment(), hot.dict(), compressionLevel);
        long compressNs = System.nanoTime() - compressStartNs;
        long compLen = payload.length;

        long checksumStartNs = System.nanoTime();
        CRC32 crc = TL_CRC32.get();
        crc.reset();
        crc.update(payload, 0, payload.length);
        long checksum = crc.getValue();
        long checksumNs = System.nanoTime() - checksumStartNs;

        int outLen = 32 + payload.length + 8;
        byte[] out = new byte[outLen];
        ByteBuffer outBuf = ByteBuffer.wrap(out, 0, outLen);
        outBuf.putLong(LINEAR_SIGNATURE);
        outBuf.put(IcRegionCodec.IC_VERSION);
        outBuf.putLong(newestTsSnap);
        outBuf.put(CompressionAlgorithm.encodeZstd(Math.max(1, Math.min(21, compressionLevel))));
        outBuf.putShort((short) countSnap);
        outBuf.putInt(payload.length);
        outBuf.putLong(checksum);
        outBuf.put(payload);
        outBuf.putLong(LINEAR_SIGNATURE);

        Path wip = path.resolveSibling(path.getFileName() + ".wip");
        long writeNs = 0L;
        long syncNs = 0L;
        long renameNs;
        RegionFileGuard.Entry guard = RegionFileGuard.of(normalizedPath);
        guard.lock.lock();
        try {
        // Always fsync before the rename, whatever sync-chunk-writes says: an
        // atomic rename of unsynced data can leave a zero-length region after
        // a power loss. The flush runs off the server thread, so this is cheap.
        long writeStartNs = System.nanoTime();
        syncNs = AtomicFiles.writeSynced(wip, out, 0, outLen);
        writeNs = System.nanoTime() - writeStartNs - syncNs;

        long renameStartNs = System.nanoTime();
        AtomicFiles.commit(wip, path);
        guard.bump();
        renameNs = System.nanoTime() - renameStartNs;
        } finally {
            guard.lock.unlock();
        }

        long elapsedNs = snapshotNs + (System.nanoTime() - startNs);
        long elapsedMs = elapsedNs / 1_000_000L;
        IntercoolerStats.recordRegionFlush(
                elapsedNs, bodySize, compLen,
                snapshotNs, buildNs, compressNs, checksumNs, writeNs, syncNs, renameNs);
        StoragePolicyManager.recordRegionFlush(path, elapsedNs, bodySize, compLen, compressionLevel);
        int  threshold = IntercoolerConfig.getSlowIoThresholdMs();
        if (threshold >= 0 && elapsedMs > threshold) {
            double savedPct = bodySize > 0 ? (1.0 - (double) compLen / bodySize) * 100.0 : 0.0;
            double throughputMBs = compressNs > 0
                    ? (bodySize / (1024.0 * 1024.0)) / (compressNs / 1_000_000_000.0)
                    : 0.0;
            IntercoolerRuntime.LOGGER.warn(
                    "[Intercooler] Slow region save: r.{}.{}.linear took {}ms (threshold {}ms).\n" +
                            "chunks={} input={}KB output={}KB saved={}% compressor=zstd level={} throughput={}MB/s\n" +
                            "timing: build={}ms compress={}ms write={}ms sync={}ms rename={}ms sync={}\n" +
                            "{}",
                    regionX, regionZ, elapsedMs, threshold,
                    countSnap, bodySize / 1024L, compLen / 1024L,
                    String.format(java.util.Locale.ROOT, "%.1f", savedPct),
                    compressionLevel,
                    String.format(java.util.Locale.ROOT, "%.2f", throughputMBs),
                    buildNs / 1_000_000L, compressNs / 1_000_000L, writeNs / 1_000_000L,
                    syncNs / 1_000_000L, renameNs / 1_000_000L, dsync,
                    diagnosticContext());
        }
    }

    private int estimateSerializedFileSize(byte[][] dataSnap, int[] sizeSnap, int[] offsetSnap,
                                           int[] tsSnap, @Nullable byte[] bodySnap,
                                           int countSnap, long totalBytesSnap) throws IOException {
        int compressionLevel = IntercoolerConfig.getCompressionLevel();
        int totalBytes = (int) Math.max(0L, totalBytesSnap);
        int bodySize = INNER_HEADER_SIZE + totalBytes;

        byte[][] bufs = TL_FLUSH_BUFS.get();
        if (bufs[0] == null || bufs[0].length < bodySize) {
            bufs[0] = new byte[bodySize];
        }
        byte[] body = bufs[0];

        serializeRegionBody(dataSnap, sizeSnap, offsetSnap, tsSnap, bodySnap, body, bodySize);

        int maxCompLen = (int) ZstdSupport.compressBound(bodySize);
        if (bufs[1] == null || bufs[1].length < maxCompLen) {
            bufs[1] = new byte[maxCompLen];
        }
        byte[] compressedBuf = bufs[1];

        long compLen = ZstdSupport.compress(compressedBuf, body, compressionLevel);
        if (ZstdSupport.isError(compLen)) {
            throw new IOException("[Intercooler] Zstd compression error while estimating size: " + ZstdSupport.getErrorName(compLen));
        }
        return 32 + (int) compLen + 8;
    }

    // -------------------------------------------------------------------------
    // Backup helpers
    // -------------------------------------------------------------------------

    public static Path backupDirFor(Path linearPath) {
        Path parent = linearPath.getParent();
        return parent == null ? Path.of("backups") : parent.resolve("backups");
    }

    public static Path legacyBackupPathFor(Path linearPath) {
        return linearPath.resolveSibling(linearPath.getFileName() + ".bak");
    }

    public static Path backupPathFor(Path linearPath) {
        return backupDirFor(linearPath).resolve(linearPath.getFileName() + ".bak");
    }

    public static void writeBackupCopy(Path linearPath) throws IOException {
        CompressionAlgorithm.Algorithm backupAlgorithm = resolveBackupAlgorithm();
        IdleRecompressor.recompressFileTo(
                linearPath, backupPathFor(linearPath), backupAlgorithm, resolveBackupTargetLevelOrQuality(backupAlgorithm));
    }

    private static CompressionAlgorithm.Algorithm resolveBackupAlgorithm() {
        return IntercoolerConfig.BROTLI.equalsIgnoreCase(IntercoolerConfig.getBackupCompressionAlgorithm())
                ? CompressionAlgorithm.Algorithm.BROTLI
                : CompressionAlgorithm.Algorithm.ZSTD;
    }

    private static int resolveBackupTargetLevelOrQuality(CompressionAlgorithm.Algorithm algorithm) {
        return algorithm == CompressionAlgorithm.Algorithm.BROTLI
                ? CompressionAlgorithm.BROTLI_QUALITY
                : CompressionAlgorithm.ZSTD_LEVEL;
    }

    private Path bakPath() {
        return backupPathFor(path);
    }

    /**
     * True if an existing on-disk backup's compression algorithm no longer
     * matches what's currently configured - e.g. the user just changed
     * backupCompressionAlgorithm. Normal backup-refresh thresholds
     * (StoragePolicyManager.shouldRefreshBackup) only look at how much chunk
     * data has changed since the last backup, so a pure config change with
     * no new edits would otherwise never trigger a refresh at all, no matter
     * how long the server runs.
     */
    private static boolean backupAlgorithmMismatchesConfig(Path bak) {
        if (!Files.exists(bak)) return false;
        try {
            byte[] header = new byte[18];
            try (java.io.InputStream in = Files.newInputStream(bak)) {
                if (in.read(header) < 18) return false;
            }
            CompressionAlgorithm.Encoded current = CompressionAlgorithm.decode(header[17] & 0xFF);
            CompressionAlgorithm.Algorithm configured =
                    IntercoolerConfig.BROTLI.equalsIgnoreCase(IntercoolerConfig.getBackupCompressionAlgorithm())
                            ? CompressionAlgorithm.Algorithm.BROTLI
                            : CompressionAlgorithm.Algorithm.ZSTD;
            return current.algorithm() != configured;
        } catch (IOException | IllegalArgumentException e) {
            return false; // unreadable/corrupt - other paths already handle that; don't force anything here
        }
    }

    /**
     * Backups running when the world closes are interrupted by shutdownBackupExecutor(); those
     * exceptions carry no message (it used to log "...: null"). Log them quietly, and name the
     * exception for every other failure.
     */
    private static void logBackupFailure(String what, Path src, IOException e) {
        boolean shutdown = e instanceof java.nio.channels.ClosedByInterruptException
                || e instanceof java.io.InterruptedIOException
                || e instanceof java.nio.channels.ClosedChannelException
                || Thread.currentThread().isInterrupted();
        if (shutdown) {
            IntercoolerRuntime.LOGGER.debug("[Intercooler] Backup of {} interrupted by shutdown, will retry next time ({})",
                    src.getFileName(), e.getClass().getSimpleName());
            return;
        }
        String detail = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
        IntercoolerRuntime.LOGGER.warn("[Intercooler] Could not {} backup for {}: {}", what, src.getFileName(), detail);
    }

    private void createBackupIfAbsent(long scheduledMutationVersion) {
        if (backedUp) return;
        backedUp = true; // set eagerly so concurrent flushes don't double-submit
        Path bak = bakPath();
        if (Files.exists(bak)) {
            backupCompletedAtMs = backupLastModifiedMs(bak);
            return;
        }
        final Path src = path;
        try {
            getBackupExecutor().submit(() -> {
                try {
                    CompressionAlgorithm.Algorithm algorithm = resolveBackupAlgorithm();
                    IdleRecompressor.recompressFileTo(src, bak, algorithm, resolveBackupTargetLevelOrQuality(algorithm), true);
                    completeBackupTask(scheduledMutationVersion);
                    IntercoolerRuntime.LOGGER.debug("[Intercooler] Created backup: {}", bak.getFileName());
                } catch (IOException e) {
                    logBackupFailure("create", src, e);
                    lock.writeLock().lock();
                    try {
                        backedUp = false; // allow retry on next flush
                        backupCompletedAtMs = 0L;
                    } finally {
                        lock.writeLock().unlock();
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            lock.writeLock().lock();
            try {
                backedUp = false;
                backupCompletedAtMs = 0L;
            } finally {
                lock.writeLock().unlock();
            }
            IntercoolerRuntime.LOGGER.warn("[Intercooler] Backup task rejected for {}: {}",
                    src.getFileName(), e.getMessage());
        }
    }

    private void refreshBackup(long scheduledMutationVersion, int changedChunkCount, long changedBytes) {
        Path bak = bakPath();
        final Path src = path;
        try {
            getBackupExecutor().submit(() -> {
                try {
                    CompressionAlgorithm.Algorithm algorithm = resolveBackupAlgorithm();
                    IdleRecompressor.recompressFileTo(src, bak, algorithm, resolveBackupTargetLevelOrQuality(algorithm),true);
                    completeBackupTask(scheduledMutationVersion);
                    IntercoolerRuntime.LOGGER.debug("[Intercooler] Refreshed backup: {} ({} changed chunk(s), {} changed byte(s))",
                            bak.getFileName(), changedChunkCount, changedBytes);
                } catch (IOException e) {
                    clearBackupRefreshQueued();
                    logBackupFailure("refresh", src, e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            clearBackupRefreshQueued();
            IntercoolerRuntime.LOGGER.warn("[Intercooler] Backup refresh task rejected for {}: {}",
                    src.getFileName(), e.getMessage());
        }
    }

    static void awaitBackupTasks() throws IOException {
        try {
            getBackupExecutor().submit(() -> null).get(5L, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("[Intercooler] Interrupted while waiting for backup tasks.", e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IOException("[Intercooler] Backup task failed while draining executor.", cause);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new IOException("[Intercooler] Timed out while waiting for backup tasks.", e);
        }
    }

    // -------------------------------------------------------------------------
    // Static utility: verify a file on disk without opening it as a region.
    // -------------------------------------------------------------------------

    public static VerifyResult verifyOnDisk(Path file) {
        return verifyOnDisk(file, false);
    }

    /**
     * Same as {@link #verifyOnDisk(Path)}, but when {@code deep} is true also
     * parses every stored chunk's NBT (not just the container structure and
     * checksum), catching per-chunk corruption that a passing CRC and matching
     * chunk-size table alone would not reveal.
     */
    public static VerifyResult verifyOnDisk(Path file, boolean deep) {
        try {
            EncodedLinearFile encoded = readEncodedLinearFile(file);
            ValidationResult validated = validateEncodedLinearFile(file, encoded);
            int corruptChunkCount = -1;
            if (deep) {
                corruptChunkCount = countCorruptChunks(validated.decompressedBody, validated.parsedChunkSizes);
            }
            if (corruptChunkCount > 0) {
                return VerifyResult.corruptChunks(validated.hasCRC, validated.realChunkCount,
                        corruptChunkCount, encoded.compressedBodyLength);
            }
            return VerifyResult.ok(validated.hasCRC, validated.realChunkCount,
                    corruptChunkCount, encoded.compressedBodyLength);
        } catch (IOException e) {
            String msg = e.getMessage();
            return VerifyResult.fail(msg != null && msg.startsWith("[Intercooler]") ? msg : "I/O error: " + msg);
        }
    }

    /** Deep-check helper: tries to parse each present chunk's NBT, returns how many failed. */
    private static int countCorruptChunks(byte[] decompressed, int[] parsedChunkSizes) {
        int offset = INNER_HEADER_SIZE;
        int corrupt = 0;
        for (int i = 0; i < CHUNK_COUNT; i++) {
            int len = parsedChunkSizes[i];
            if (len <= 0) continue;
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(decompressed, offset, len))) {
                NbtIo.read(in);
            } catch (Exception e) {
                corrupt++;
            }
            offset += len;
        }
        return corrupt;
    }

    static EncodedLinearFile readEncodedLinearFile(Path src) throws IOException {
        long fileSize = Files.size(src);
        if (fileSize < 40L) {
            throw new IOException("[Intercooler] File too short (" + fileSize + " bytes): " + src);
        }
        long compressedBodyLengthLong = fileSize - 40L;
        if (compressedBodyLengthLong <= 0L || compressedBodyLengthLong > Integer.MAX_VALUE) {
            throw new IOException("[Intercooler] Invalid compressed body length in: " + src);
        }
        int compressedBodyLength = (int) compressedBodyLengthLong;

        byte[] header = new byte[32];
        byte[][] readBufs = TL_READ_BUFS.get();
        if (readBufs[0] == null || readBufs[0].length < compressedBodyLength) {
            readBufs[0] = new byte[compressedBodyLength];
        }
        byte[] compressedBody = readBufs[0];
        byte[] footer = new byte[8];

        try (FileChannel channel = FileChannel.open(src, StandardOpenOption.READ)) {
            readFully(channel, ByteBuffer.wrap(header), src, "header");
            readFully(channel, ByteBuffer.wrap(compressedBody, 0, compressedBodyLength), src, "compressed body");
            readFully(channel, ByteBuffer.wrap(footer), src, "footer");
        }

        return new EncodedLinearFile(
                readLongBigEndian(header, 0),
                readLongBigEndian(footer, 0),
                header[8],
                readLongBigEndian(header, 9),
                header[17],
                readShortBigEndian(header, 18),
                readLongBigEndian(header, 24),
                compressedBody,
                compressedBodyLength
        );
    }

    private static void readFully(FileChannel channel, ByteBuffer buffer, Path src, String section) throws IOException {
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) {
                throw new EOFException("[Intercooler] Unexpected EOF while reading " + section + " from: " + src);
            }
        }
    }

    private LoadValidationResult loadValidatedEncodedLinearFile(Path src, EncodedLinearFile encoded) throws IOException {
        long verifyNs = verifyEncodedLinearFile(src, encoded);
        DecompressedBody decompressed = decompressEncodedLinearFile(src, encoded);
        byte[] body = decompressed.bytes;
        if (body.length < INNER_HEADER_SIZE) {
            throw new IOException("[Intercooler] Decompressed body too short in: " + src);
        }

        long parseStartNs = System.nanoTime();
        Arrays.fill(chunkData, null);
        loadedBody = body;
        materializedBytes = 0L;
        resetEncodedState();
        IcRegionCodec.Decoded ic = decompressed.ic;
        if (ic != null) {
            for (int i = 0; i < CHUNK_COUNT; i++) frames[i] = ic.frames[i];
            inSegment.or(ic.inSegment);
            segment = ic.segment;
            boolean hasFrames = false;
            for (byte[] f : ic.frames) if (f != null) { hasFrames = true; break; }
            if (hasFrames) {
                regionDict = ic.dict;
                regionDictFixed = true;
            }
        }

        int headerPos = 0;
        int offset = INNER_HEADER_SIZE;
        long totalSz = 0L;
        int realCount = 0;
        for (int i = 0; i < CHUNK_COUNT; i++) {
            int chunkSize = readIntBigEndian(body, headerPos);
            int timestamp = readIntBigEndian(body, headerPos + 4);
            headerPos += 8;
            if (chunkSize < 0) {
                throw new IOException("[Intercooler] Negative chunk size in: " + src + " at local index " + i);
            }

            chunkSizes[i] = chunkSize;
            timestamps[i] = timestamp;
            if (chunkSize > 0) {
                chunkOffsets[i] = offset;
                realCount++;
            } else {
                chunkOffsets[i] = 0;
            }
            offset += chunkSize;
            totalSz += chunkSize;
        }

        if (offset != body.length) {
            throw new IOException("[Intercooler] Inner size mismatch in: " + src
                    + " (expected " + offset + ", got " + body.length + ")");
        }
        if (realCount != encoded.chunkCount) {
            throw new IOException("[Intercooler] Chunk count mismatch in: " + src
                    + " (header says " + encoded.chunkCount + ", counted " + realCount + ")");
        }

        newestTimestamp = encoded.newestTimestamp;
        chunkCount = realCount;
        totalDataBytes = totalSz;
        long parseNs = System.nanoTime() - parseStartNs;
        return new LoadValidationResult(verifyNs, decompressed.elapsedNs, parseNs, body.length);
    }

    private static ValidationResult validateEncodedLinearFile(Path src, EncodedLinearFile encoded) throws IOException {
        long verifyNs = verifyEncodedLinearFile(src, encoded);
        DecompressedBody decompressedBody = decompressEncodedLinearFile(src, encoded);
        byte[] decompressed = decompressedBody.bytes;
        long decompressNs = decompressedBody.elapsedNs;

        if (decompressed.length < INNER_HEADER_SIZE) {
            throw new IOException("[Intercooler] Decompressed body too short in: " + src);
        }

        long parseStartNs = System.nanoTime();
        int[] parsedChunkSizes = new int[CHUNK_COUNT];
        int[] parsedTimestamps = new int[CHUNK_COUNT];
        long totalSz = 0L;
        int realCount = 0;
        int headerPos = 0;
        for (int i = 0; i < CHUNK_COUNT; i++) {
            int chunkSize = readIntBigEndian(decompressed, headerPos);
            int timestamp = readIntBigEndian(decompressed, headerPos + 4);
            headerPos += 8;
            if (chunkSize < 0) {
                throw new IOException("[Intercooler] Negative chunk size in: " + src + " at local index " + i);
            }
            parsedChunkSizes[i] = chunkSize;
            parsedTimestamps[i] = timestamp;
            totalSz += chunkSize;
            if (chunkSize > 0) {
                realCount++;
            }
        }

        if (INNER_HEADER_SIZE + totalSz != decompressed.length) {
            throw new IOException("[Intercooler] Inner size mismatch in: " + src
                    + " (expected " + (INNER_HEADER_SIZE + totalSz) + ", got " + decompressed.length + ")");
        }

        if (realCount != encoded.chunkCount) {
            throw new IOException("[Intercooler] Chunk count mismatch in: " + src
                    + " (header says " + encoded.chunkCount + ", counted " + realCount + ")");
        }
        long parseNs = System.nanoTime() - parseStartNs;

        return new ValidationResult(
                encoded.newestTimestamp,
                (encoded.storedCRC & 0xFFFFFFFFL) != 0L,
                decompressed,
                parsedChunkSizes,
                parsedTimestamps,
                realCount,
                totalSz,
                verifyNs,
                decompressNs,
                parseNs
        );
    }

    private static long verifyEncodedLinearFile(Path src, EncodedLinearFile encoded) throws IOException {
        long verifyStartNs = System.nanoTime();
        if (encoded.headerSignature != LINEAR_SIGNATURE) {
            throw new IOException("[Intercooler] Bad header signature in: " + src);
        }
        if (encoded.version != LINEAR_VERSION && encoded.version != IcRegionCodec.IC_VERSION) {
            throw new IOException("[Intercooler] Unsupported version " + encoded.version + " in: " + src);
        }
        if (encoded.footerSignature != LINEAR_SIGNATURE) {
            throw new IOException("[Intercooler] Bad footer signature in: " + src);
        }

        // Only the lower 32 bits of this field are ever a real CRC32 - the upper
        // 32 bits are reused to store a Brotli-compressed file's decompressed
        // size (see decompressEncodedLinearFile below). Every file ever written
        // before Brotli support existed has zero in the upper bits already, so
        // this masking is fully backward compatible.
        long storedCrc32 = encoded.storedCRC & 0xFFFFFFFFL;
        if (storedCrc32 != 0L) {
            CRC32 crc = TL_CRC32.get();
            crc.reset();
            crc.update(encoded.compressedBody, 0, encoded.compressedBodyLength);
            if (crc.getValue() != storedCrc32) {
                throw new IOException("[Intercooler] CRC32 checksum mismatch in: " + src
                        + " (expected " + storedCrc32 + ", got " + crc.getValue() + ")");
            }
        }
        return System.nanoTime() - verifyStartNs;
    }

    static DecompressedBody decompressEncodedLinearFile(Path src, EncodedLinearFile encoded) throws IOException {
        long decompressStartNs = System.nanoTime();
        if (encoded.version == IcRegionCodec.IC_VERSION) {
            try {
                IcRegionCodec.Decoded d = IcRegionCodec.decode(encoded.compressedBody, encoded.compressedBodyLength);
                return new DecompressedBody(d.body, System.nanoTime() - decompressStartNs, d);
            } catch (IOException | RuntimeException e) {
                throw new IOException("[Intercooler] Could not decode " + src.getFileName() + ": " + e.getMessage(), e);
            }
        }

        CompressionAlgorithm.Encoded algo;
        try {
            algo = CompressionAlgorithm.decode(encoded.compressionLevel & 0xFF);
        } catch (IllegalArgumentException e) {
            throw new IOException("[Intercooler] " + e.getMessage() + " in: " + src, e);
        }

        byte[] decompressed;
        if (algo.algorithm() == CompressionAlgorithm.Algorithm.BROTLI) {
            // Brotli has no equivalent to Zstd's embedded frame content-size, so
            // the real decompressed size is stored in the upper 32 bits of the
            // outer header's checksum field by whatever wrote this file
            // (IdleRecompressor.recompressFileTo) - see the CRC masking change
            // above for why that's safe to reuse.
            int decompressedSizeHint = (int) (encoded.storedCRC >>> 32);
            if (decompressedSizeHint <= 0) {
                throw new IOException(
                        "[Intercooler] Missing decompressed size for Brotli-compressed file: " + src);
            }
            try {
                decompressed = BrotliSupport.decompress(
                        encoded.compressedBody, 0, encoded.compressedBodyLength, decompressedSizeHint);
            } catch (RuntimeException e) {
                throw new IOException("[Intercooler] Brotli decompression failed in: " + src, e);
            }
        } else {
            long expectedDecompSize = ZstdSupport.decompressedSize(
                    encoded.compressedBody, 0, encoded.compressedBodyLength);
            if (expectedDecompSize <= 0 || expectedDecompSize > Integer.MAX_VALUE) {
                throw new IOException("[Intercooler] Cannot determine decompressed size in: " + src);
            }
            decompressed = new byte[(int) expectedDecompSize];
            long result = ZstdSupport.decompress(
                    decompressed, 0, decompressed.length,
                    encoded.compressedBody, 0, encoded.compressedBodyLength);
            if (ZstdSupport.isError(result)) {
                throw new IOException(
                        "[Intercooler] Zstd error (" + ZstdSupport.getErrorName(result) + ") in: " + src);
            }
            if (result != expectedDecompSize) {
                throw new IOException("[Intercooler] Decompressed size mismatch in: " + src);
            }
        }
        return new DecompressedBody(decompressed, System.nanoTime() - decompressStartNs);
    }

    static final class EncodedLinearFile {
        final long headerSignature;
        final long footerSignature;
        final byte version;
        final long newestTimestamp;
        final byte compressionLevel;
        final short chunkCount;
        final long storedCRC;
        final byte[] compressedBody;
        final int compressedBodyLength;

        EncodedLinearFile(long headerSignature, long footerSignature, byte version,
                          long newestTimestamp, byte compressionLevel, short chunkCount,
                          long storedCRC, byte[] compressedBody, int compressedBodyLength) {
            this.headerSignature = headerSignature;
            this.footerSignature = footerSignature;
            this.version = version;
            this.newestTimestamp = newestTimestamp;
            this.compressionLevel = compressionLevel;
            this.chunkCount = chunkCount;
            this.storedCRC = storedCRC;
            this.compressedBody = compressedBody;
            this.compressedBodyLength = compressedBodyLength;
        }
    }

    static final class DecompressedBody {
        final byte[] bytes;
        final long elapsedNs;
        @Nullable final IcRegionCodec.Decoded ic;

        private DecompressedBody(byte[] bytes, long elapsedNs) {
            this(bytes, elapsedNs, null);
        }

        private DecompressedBody(byte[] bytes, long elapsedNs, @Nullable IcRegionCodec.Decoded ic) {
            this.bytes = bytes;
            this.elapsedNs = elapsedNs;
            this.ic = ic;
        }
    }

    private static final class ValidationResult {
        final long newestTimestamp;
        final boolean hasCRC;
        final byte[] decompressedBody;
        final int[] parsedChunkSizes;
        final int[] parsedTimestamps;
        final int realChunkCount;
        final long totalChunkBytes;
        final long verifyNs;
        final long decompressNs;
        final long parseNs;

        private ValidationResult(long newestTimestamp, boolean hasCRC, byte[] decompressedBody,
                                 int[] parsedChunkSizes, int[] parsedTimestamps,
                                 int realChunkCount, long totalChunkBytes,
                                 long verifyNs, long decompressNs, long parseNs) {
            this.newestTimestamp = newestTimestamp;
            this.hasCRC = hasCRC;
            this.decompressedBody = decompressedBody;
            this.parsedChunkSizes = parsedChunkSizes;
            this.parsedTimestamps = parsedTimestamps;
            this.realChunkCount = realChunkCount;
            this.totalChunkBytes = totalChunkBytes;
            this.verifyNs = verifyNs;
            this.decompressNs = decompressNs;
            this.parseNs = parseNs;
        }
    }

    private static final class LoadValidationResult {
        final long verifyNs;
        final long decompressNs;
        final long parseNs;
        final int  decompressedSize;

        private LoadValidationResult(long verifyNs, long decompressNs, long parseNs, int decompressedSize) {
            this.verifyNs = verifyNs;
            this.decompressNs = decompressNs;
            this.parseNs = parseNs;
            this.decompressedSize = decompressedSize;
        }
    }

    public static class VerifyResult {
        public final boolean ok;
        public final boolean hasCRC;         // false = Python-written or pre-1.0 file (no checksum)
        public final String  reason;
        public final int     chunkCount;      // chunks present per header, -1 if never reached (early failure)
        public final int     corruptChunkCount; // -1 = deep check not requested
        public final long    compressedBytes;   // -1 if never reached (early failure)

        private VerifyResult(boolean ok, boolean hasCRC, String reason,
                             int chunkCount, int corruptChunkCount, long compressedBytes) {
            this.ok     = ok;
            this.hasCRC = hasCRC;
            this.reason = reason;
            this.chunkCount = chunkCount;
            this.corruptChunkCount = corruptChunkCount;
            this.compressedBytes = compressedBytes;
        }

        static VerifyResult ok(boolean hasCRC, int chunkCount, int corruptChunkCount, long compressedBytes) {
            return new VerifyResult(true, hasCRC, null, chunkCount, corruptChunkCount, compressedBytes);
        }

        static VerifyResult corruptChunks(boolean hasCRC, int chunkCount, int corruptChunkCount, long compressedBytes) {
            return new VerifyResult(false, hasCRC, corruptChunkCount + " chunk(s) failed NBT parsing",
                    chunkCount, corruptChunkCount, compressedBytes);
        }

        static VerifyResult fail(String why) {
            return new VerifyResult(false, false, why, -1, -1, -1L);
        }
    }

    private void serializeRegionBody(byte[][] dataSnap, int[] sizeSnap, int[] offsetSnap,
                                     int[] tsSnap, @Nullable byte[] bodySnap,
                                     byte[] body, int bodySize) throws IOException {
        int headerPos = 0;
        for (int i = 0; i < CHUNK_COUNT; i++) {
            putIntBigEndian(body, headerPos, sizeSnap[i]);
            putIntBigEndian(body, headerPos + 4, tsSnap[i]);
            headerPos += 8;
        }

        int destPos = INNER_HEADER_SIZE;
        int pendingSrcPos = -1;
        int pendingLen = 0;
        for (int i = 0; i < CHUNK_COUNT; i++) {
            int len = sizeSnap[i];
            if (len <= 0) {
                continue;
            }

            byte[] direct = dataSnap[i];
            if (direct != null) {
                if (pendingLen > 0) {
                    System.arraycopy(bodySnap, pendingSrcPos, body, destPos, pendingLen);
                    destPos += pendingLen;
                    pendingLen = 0;
                }
                System.arraycopy(direct, 0, body, destPos, len);
                destPos += len;
                continue;
            }

            if (bodySnap == null) {
                throw new IOException("[Intercooler] Missing loaded body while serializing " + path.getFileName());
            }

            int srcPos = offsetSnap[i];
            if (pendingLen == 0) {
                pendingSrcPos = srcPos;
                pendingLen = len;
            } else if (pendingSrcPos + pendingLen == srcPos) {
                pendingLen += len;
            } else {
                System.arraycopy(bodySnap, pendingSrcPos, body, destPos, pendingLen);
                destPos += pendingLen;
                pendingSrcPos = srcPos;
                pendingLen = len;
            }
        }

        if (pendingLen > 0) {
            System.arraycopy(bodySnap, pendingSrcPos, body, destPos, pendingLen);
            destPos += pendingLen;
        }

        if (destPos != bodySize) {
            throw new IOException("[Intercooler] Serialized body size mismatch for " + path.getFileName()
                    + " (expected " + bodySize + ", got " + destPos + ")");
        }
    }

    private static void putIntBigEndian(byte[] dest, int offset, int value) {
        dest[offset] = (byte) (value >>> 24);
        dest[offset + 1] = (byte) (value >>> 16);
        dest[offset + 2] = (byte) (value >>> 8);
        dest[offset + 3] = (byte) value;
    }

    private static int readIntBigEndian(byte[] src, int offset) {
        return ((src[offset] & 0xFF) << 24)
                | ((src[offset + 1] & 0xFF) << 16)
                | ((src[offset + 2] & 0xFF) << 8)
                | (src[offset + 3] & 0xFF);
    }

    private static short readShortBigEndian(byte[] src, int offset) {
        return (short) (((src[offset] & 0xFF) << 8) | (src[offset + 1] & 0xFF));
    }

    private static long readLongBigEndian(byte[] src, int offset) {
        return ((long) (src[offset] & 0xFF) << 56)
                | ((long) (src[offset + 1] & 0xFF) << 48)
                | ((long) (src[offset + 2] & 0xFF) << 40)
                | ((long) (src[offset + 3] & 0xFF) << 32)
                | ((long) (src[offset + 4] & 0xFF) << 24)
                | ((long) (src[offset + 5] & 0xFF) << 16)
                | ((long) (src[offset + 6] & 0xFF) << 8)
                | ((long) (src[offset + 7] & 0xFF));
    }

    private void commitChunkBytes(int idx, byte[] newData, int newLen) {
        if (newLen < 0 || newLen > newData.length) {
            throw new IllegalArgumentException("chunk length out of bounds: " + newLen + " / " + newData.length);
        }

        byte[] ownedData = compactDirectBufferIfNeeded(newData, newLen);
        int ts = (int) (stateNowMs() / 1000L);

        lock.writeLock().lock();
        try {
            byte[] oldDirect = chunkData[idx];
            int oldDirectLen = oldDirect != null ? oldDirect.length : 0;
            int oldLen = chunkLength(idx);

            if (newLen == 0) {
                chunkData[idx] = null;
                chunkSizes[idx] = 0;
                chunkOffsets[idx] = 0;
                timestamps[idx] = 0;
            } else {
                chunkData[idx] = ownedData;
                chunkSizes[idx] = newLen;
                chunkOffsets[idx] = 0;
                timestamps[idx] = ts;
                if (ts > newestTimestamp) newestTimestamp = ts;
            }

            if (oldLen == 0 && newLen > 0) chunkCount++;
            else if (oldLen > 0 && newLen == 0) chunkCount--;
            totalDataBytes += newLen - oldLen;
            materializedBytes += (ownedData != null ? ownedData.length : 0) - oldDirectLen;

            noteBackupChange(idx, oldLen, newLen);
            markDirtyNow();
        } finally {
            lock.writeLock().unlock();
        }
        StoragePolicyManager.recordChunkWriteNormalized(normalizedPath, newLen);
    }

    private static byte[] compactDirectBufferIfNeeded(byte[] buffer, int size) {
        if (size == 0) return EMPTY_BYTES;
        if (buffer.length == size) return buffer;

        long slack = (long) buffer.length - size;
        if (slack > MAX_DIRECT_BUFFER_SLACK_BYTES && buffer.length > size * 2L) {
            return Arrays.copyOf(buffer, size);
        }
        return buffer;
    }

    private static final class ChunkWriteOutputStream extends OutputStream {
        private final LinearRegionFile owner;
        private final int chunkIndex;
        private byte[] buffer;
        private int count;
        private boolean closed;

        private ChunkWriteOutputStream(LinearRegionFile owner, int chunkIndex, int initialCapacity) {
            this.owner = owner;
            this.chunkIndex = chunkIndex;
            this.buffer = new byte[Math.max(initialCapacity, MIN_CHUNK_WRITE_CAPACITY)];
        }

        @Override
        public void write(int b) throws IOException {
            ensureOpen();
            ensureCapacity(count + 1);
            buffer[count++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            ensureOpen();
            if (b == null) throw new NullPointerException("b");
            if (off < 0 || len < 0 || off + len > b.length) {
                throw new IndexOutOfBoundsException("off=" + off + ", len=" + len + ", size=" + b.length);
            }
            if (len == 0) return;
            ensureCapacity(count + len);
            System.arraycopy(b, off, buffer, count, len);
            count += len;
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            owner.commitChunkBytes(chunkIndex, buffer, count);
            buffer = EMPTY_BYTES;
        }

        private void ensureOpen() throws IOException {
            if (closed) throw new IOException("stream closed");
        }

        private void ensureCapacity(int minCapacity) {
            if (minCapacity <= buffer.length) return;

            int newCapacity = Math.max(buffer.length << 1, minCapacity);
            if (newCapacity < 0) {
                throw new OutOfMemoryError("chunk buffer too large");
            }
            buffer = Arrays.copyOf(buffer, newCapacity);
        }
    }

    /**
     * Shuts down the backup executor on server stop.
     * Backup writes use a separate .recompress.wip + atomic rename path, so they
     * are safe to abandon on shutdown. Give them a brief grace period, then stop
     * waiting so singleplayer logout is never held hostage by best-effort backups.
     */
    public static void shutdownBackupExecutor() {
        java.util.concurrent.ExecutorService executor;
        synchronized (LinearRegionFile.class) {
            executor = backupExecutor;
            backupExecutor = null;
        }
        if (executor == null) return;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(250, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }

    /**
     * Builds a diagnostic string to append to slow-save/slow-load warnings,
     * useful to have in reports.
     */
    public static String diagnosticContext() {
        Runtime runtime = Runtime.getRuntime();
        long maxHeap = runtime.maxMemory();
        long usedHeap = runtime.totalMemory() - runtime.freeMemory();

        long totalGcCount = 0L;
        long totalGcTimeMs = 0L;
        StringBuilder gcNames = new StringBuilder();
        for (java.lang.management.GarbageCollectorMXBean gcBean :
                java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            long count = gcBean.getCollectionCount();
            long time = gcBean.getCollectionTime();
            if (count > 0) totalGcCount += count;
            if (time > 0) totalGcTimeMs += time;
            if (!gcNames.isEmpty()) gcNames.append('+');
            gcNames.append(gcBean.getName());
        }

        String cpuLoad = com.ryanmichalak.intercooler.CpuLoadSampler.sample().describe();

        int backlog = StoragePolicyManager.debugSnapshot().backlog();

        return String.format(java.util.Locale.ROOT,
                "runtime: thread=%s priority=%d cpuLoad=%s cores=%d%n" +
                        "queue: pendingFlushes=%d openRegions=%d recompressing=%b pregen=%b%n" +
                        "memory: heap=%.0f/%.0fMB%n" +
                        "gc[cumulative]: %s %d collections/%dms%n" +
                        "java=%s os=%s/%s",
                Thread.currentThread().getName(), Thread.currentThread().getPriority(),
                cpuLoad, runtime.availableProcessors(),
                backlog, ALL_OPEN.size(), IdleRecompressor.isRunning(), DHPregenMonitor.isPregenActive(),
                usedHeap / (1024.0 * 1024.0), maxHeap / (1024.0 * 1024.0),
                gcNames, totalGcCount, totalGcTimeMs,
                System.getProperty("java.version"), System.getProperty("os.name"), System.getProperty("os.arch"));
    }

    private static long stateNowNs() {
        Long fixedNow = testStateNowNs;
        return fixedNow != null ? fixedNow : System.nanoTime();
    }

    private static long stateNowMs() {
        Long fixedNow = testStateNowMs;
        return fixedNow != null ? fixedNow : System.currentTimeMillis();
    }
}
