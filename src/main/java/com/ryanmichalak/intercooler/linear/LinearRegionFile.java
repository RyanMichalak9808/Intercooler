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
    private static final int PACK_BATCH = 32;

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

    // Reusable byte-array buffer per read thread for the *compressed* body read from disk.
    // Safe to pool because it is only ever used as decompression input and is never
    // retained after decompress() returns — true for every current caller (resident
    // region load, verifyOnDisk, and IdleRecompressor recompression).
    private static final ThreadLocal<byte[][]> TL_READ_BUFS =
            ThreadLocal.withInitial(() -> new byte[1][]);

    // Throttle the disk-space syscall to at most once per minute per flush thread.
    private static final ThreadLocal<Long> TL_LAST_DISK_CHECK =
            ThreadLocal.withInitial(() -> 0L);

    // Rate-limits the proactive idle-resident-release scan below - independent of the
    // pressure-gated trim's own timer, so it can't be starved out by pressure-trim activity.
    private static final AtomicLong LAST_IDLE_RELEASE_NS = new AtomicLong(0L);
    private static final long IDLE_RELEASE_SCAN_INTERVAL_NS = 5_000_000_000L; // 5s
    private static final long IDLE_RELEASE_NS = 600_000_000_000L;           // 10 min
    private static final long IDLE_RELEASE_LOW_MEMORY_NS = 90_000_000_000L; // 90s
    private static final int  LOW_HEADROOM_PERCENT = 20;
    /** Over budget, even regions used this recently may go (they are read back in milliseconds). */
    private static final long OVER_BUDGET_MIN_IDLE_NS = 3_000_000_000L;     // 3s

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
     * Unpacked chunk bytes, only while a chunk waits to be packed: {@code chunkData[i]} holds
     * them at {@code chunkOffsets[i]} (several chunks can share one array). As soon as
     * {@link RegionPacker} or a flush has made a frame for the chunk they are dropped, so an
     * open region costs about as much memory as its file.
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
    /** Heap held by unpacked chunk bytes, and by frames plus cold pieces. Written under the write lock. */
    private volatile long rawBytes = 0L;
    private volatile long packedBytes = 0L;
    /** Chunk writes that were started but not committed yet; such a region must not be unloaded. */
    private final java.util.concurrent.atomic.AtomicInteger openWrites = new java.util.concurrent.atomic.AtomicInteger();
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

    // ---- Intercooler encoded state (guarded by lock) ----
    /** Compressed hot frame for each chunk's CURRENT bytes, or null if it must be (re)compressed. */
    private final byte[][] frames = new byte[CHUNK_COUNT][];
    /** Chunks whose current bytes are exactly what the carried-over cold segment holds. */
    private final BitSet inSegment = new BitSet(CHUNK_COUNT);
    /** Bumped on every mutation of a chunk; guards frames computed outside the lock. */
    private final int[] chunkVersion = new int[CHUNK_COUNT];
    /** Pieces of the cold segment, still packed. Each is unpacked only when one of its chunks is read. */
    private List<IcRegionCodec.SegPart> segParts = List.of();
    private boolean segLightStripped;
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
            if (rawBytes > 0L) RegionPacker.submit(this);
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
        setFrame(idx, null);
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

    /** Drops everything held for this region. Caller holds the write lock. */
    private void clearContents() {
        Arrays.fill(chunkData, null);
        Arrays.fill(chunkSizes, 0);
        Arrays.fill(chunkOffsets, 0);
        Arrays.fill(timestamps, 0);
        chunkCount = 0;
        totalDataBytes = 0L;
        newestTimestamp = 0L;
        RegionPacker.addWaiting(-rawBytes);
        rawBytes = 0L;
        packedBytes = 0L;
        Arrays.fill(frames, null);
        inSegment.clear();
        segParts = List.of();
        segLightStripped = false;
        regionDict = null;
        regionDictFixed = false;
        for (int i = 0; i < CHUNK_COUNT; i++) chunkVersion[i]++;
    }

    /** Sets or clears the unpacked bytes of a chunk. Caller holds the write lock; the size must be set after. */
    private void setRaw(int idx, @Nullable byte[] data, int off, int len) {
        long delta = (data != null ? len : 0) - (chunkData[idx] != null ? chunkSizes[idx] : 0);
        chunkData[idx] = data;
        chunkOffsets[idx] = data != null ? off : 0;
        rawBytes += delta;
        RegionPacker.addWaiting(delta);
    }

    private void setFrame(int idx, @Nullable byte[] frame) {
        packedBytes += (frame != null ? frame.length : 0) - (frames[idx] != null ? frames[idx].length : 0);
        frames[idx] = frame;
    }

    private void setSegParts(List<IcRegionCodec.SegPart> parts) {
        for (IcRegionCodec.SegPart p : segParts) packedBytes -= p.len;
        for (IcRegionCodec.SegPart p : parts) packedBytes += p.len;
        segParts = parts;
    }

    private void fixRegionDict() {
        if (regionDictFixed) return;
        regionDict = IcDictionaries.forNewFrames();
        regionDictFixed = true;
    }

    private int chunkLength(int idx) {
        return chunkSizes[idx];
    }

    private boolean chunkPresent(int idx) {
        return chunkLength(idx) > 0;
    }

    private long residentBytesEstimate() {
        return loaded ? rawBytes + packedBytes : 0L;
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
            if (openWrites.get() > 0) return 0L;
            long freed = residentBytesEstimate();
            clearContents();
            loaded = false;
            IntercoolerStats.recordResidentEviction();
            StoragePolicyManager.recordResidentEviction(normalizedPath, freed);
            return freed;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Unloads clean, unpinned regions nobody has used for a while. An open region is about as
     * big as its file, and unpacking a cold one again costs a noticeable moment, so regions
     * stay for ten minutes while the heap has room and for a minute and a half when it is
     * nearly full. The budget in {@link #trimResidentDataCache} applies on top of this.
     */
    private static void releaseIdleResidentDataProactively(@Nullable LinearRegionFile keep) {
        long nowNs = stateNowNs();
        long lastScanNs = LAST_IDLE_RELEASE_NS.get();
        if (nowNs - lastScanNs < IDLE_RELEASE_SCAN_INTERVAL_NS) return;
        if (!LAST_IDLE_RELEASE_NS.compareAndSet(lastScanNs, nowNs)) return;

        long idleNs = com.ryanmichalak.intercooler.HeapGauge.headroomPercent() < LOW_HEADROOM_PERCENT
                ? IDLE_RELEASE_LOW_MEMORY_NS : IDLE_RELEASE_NS;
        int releasedRegions = 0;
        long releasedBytes = 0L;
        for (LinearRegionFile region : ALL_OPEN) {
            if (region == keep || nowNs - region.lastAccessNs < idleNs || !region.isResidentTrimCandidate()) continue;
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
        if (residentBytes > StoragePolicyManager.residentBudgetBytes()) {
            // The hot set and the recently used regions alone are over the limit: the limit wins.
            List<LinearRegionFile> rest = new ArrayList<>(ALL_OPEN);
            java.util.Map<LinearRegionFile, Long> lastUse = new IdentityHashMap<>();
            for (LinearRegionFile region : rest) lastUse.put(region, region.lastAccessNs);
            rest.sort(Comparator.comparingLong(lastUse::get));
            for (LinearRegionFile region : rest) {
                if (residentBytes <= StoragePolicyManager.residentTargetBytes()) break;
                if (region == keep || nowNs - lastUse.get(region) < OVER_BUDGET_MIN_IDLE_NS) continue;
                long freed = region.releaseResidentDataIfPossible();
                if (freed <= 0L) continue;
                residentBytes -= freed;
                trimmedRegions++;
                trimmedBytes += freed;
            }
        }
        if (trimmedRegions > 0 || trimmedBytes > 0L) {
            StoragePolicyManager.recordResidentTrim(trimmedRegions, trimmedBytes);
        }
    }

    /** Applies the memory limits even when no region is being loaded or saved. */
    public static void trimIfNeeded() {
        trimResidentDataCache(null);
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
        while (true) {
            loadIfNeeded();
            lock.readLock().lock();
            try {
                if (loaded) return chunkLength(localIndex);
            } finally {
                lock.readLock().unlock();
            }
        }
    }

    public long estimateFileSizeAfterRemoving(BitSet localChunkBits) throws IOException {
        HotSnapshot snap = snapshotLoaded();
        for (int idx = localChunkBits.nextSetBit(0); idx >= 0; idx = localChunkBits.nextSetBit(idx + 1)) {
            snap.data[idx] = null;
            snap.frames[idx] = null;
            snap.sizes[idx] = 0;
            snap.timestamps[idx] = 0;
            snap.inSegment.clear(idx);
        }
        return 40L + snap.encode(IntercoolerConfig.getCompressionLevel()).payload().length;
    }

    /** Loads the region if needed and copies its state in one step. */
    private HotSnapshot snapshotLoaded() throws IOException {
        while (true) {
            loadIfNeeded();
            markAccessed();
            lock.writeLock().lock();
            try {
                if (loaded) return new HotSnapshot(this);
            } finally {
                lock.writeLock().unlock();
            }
        }
    }

    public boolean canEvictFromCache() {
        return !dirty && !flushing && openWrites.get() == 0;
    }

    public boolean accessedWithin(long windowNs) {
        return stateNowNs() - lastAccessNs < windowNs;
    }

    public boolean hasChunk(ChunkPos pos) {
        while (true) {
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
                if (loaded) return chunkPresent(indexOf(pos)); // else: unloaded in between, try again
            } finally {
                lock.readLock().unlock();
            }
        }
    }

    /**
     * Removes a chunk entry from this region.
     * Called when c2me's direct delete path invokes RegionFile.clear(ChunkPos).
     */
    public void clearChunk(ChunkPos pos) {
        boolean changed = false;
        openWrites.incrementAndGet(); // keeps the region from being unloaded in between
        try {
            loadIfNeeded();
        } catch (IOException e) {
            openWrites.decrementAndGet();
            IntercoolerRuntime.LOGGER.error("[Intercooler] Failed to load region in clearChunk for {}: {}",
                    pos, e.getMessage());
            return;
        }
        markAccessed();
        lock.writeLock().lock();
        try {
            int idx = indexOf(pos);
            int oldLen = chunkLength(idx);
            if (oldLen > 0) {
                setRaw(idx, null, 0, 0);
                chunkSizes[idx] = 0;
                timestamps[idx] = 0;
                chunkCount--;
                totalDataBytes -= oldLen;
                noteBackupChange(idx, oldLen, 0);
                markDirtyNow();
                changed = true;
            }
        } finally {
            openWrites.decrementAndGet();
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

        openWrites.incrementAndGet(); // keeps the region from being unloaded in between
        try {
            loadIfNeeded();
        } catch (IOException | RuntimeException e) {
            openWrites.decrementAndGet();
            throw e;
        }
        markAccessed();
        lock.writeLock().lock();
        try {
            if (flushing || lastMutationNs > maxMutationTimeNs) {
                return -1;
            }

            int cleared = 0;
            for (int idx = localChunkBits.nextSetBit(0); idx >= 0; idx = localChunkBits.nextSetBit(idx + 1)) {
                int oldLen = chunkLength(idx);
                if (oldLen <= 0) continue;

                setRaw(idx, null, 0, 0);
                chunkSizes[idx] = 0;
                timestamps[idx] = 0;
                chunkCount--;
                totalDataBytes -= oldLen;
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
            openWrites.decrementAndGet();
            lock.writeLock().unlock();
        }
    }

    @Nullable
    public DataInputStream read(ChunkPos pos) throws IOException {
        boolean statsEnabled = IntercoolerStats.isEnabled();
        final int idx = indexOf(pos);
        while (true) {
            loadIfNeeded(); // outside read lock — loadIfNeeded uses write lock internally
            markAccessed();
            final byte[] raw;
            final int off;
            final int len;
            final byte[] frame;
            final IcDictionaries.Dict dict;
            IcRegionCodec.SegPart part = null;
            lock.readLock().lock();
            try {
                // Unloaded between the two lines above: load again. Reporting the chunk as
                // missing here would make the game generate it anew.
                if (!loaded) continue;
                len = chunkSizes[idx];
                if (len == 0) return null;
                raw = chunkData[idx];
                off = chunkOffsets[idx];
                frame = frames[idx];
                dict = regionDict;
                if (raw == null && frame == null) {
                    for (IcRegionCodec.SegPart p : segParts) if (p.members.get(idx)) { part = p; break; }
                    if (part == null) throw new IOException("[Intercooler] No data for chunk " + pos + " in " + path.getFileName());
                }
            } finally {
                lock.readLock().unlock();
            }

            long t = statsEnabled ? System.nanoTime() : 0L;
            ByteArrayInputStream in;
            if (raw != null) {
                in = new ByteArrayInputStream(raw, off, len);
            } else if (frame != null) {
                byte[] out = new byte[len];
                IcRegionCodec.unpackFrame(dict, frame, out, 0, len, idx);
                in = new ByteArrayInputStream(out);
            } else {
                in = unpackPart(part, idx);
                if (in == null) continue; // another thread unpacked or replaced it meanwhile
            }
            if (statsEnabled) {
                IntercoolerStats.recordChunkRead(System.nanoTime() - t);
            }
            StoragePolicyManager.recordChunkReadNormalized(normalizedPath);
            return new DataInputStream(in);
        }
    }

    /**
     * Unpacks one cold piece, keeps its chunks as unpacked bytes until {@link RegionPacker} has
     * turned them into frames, and returns chunk {@code wanted}. Returns null if that chunk no
     * longer comes from this piece. {@code wanted} is -1 when the piece is unpacked ahead of time.
     */
    @Nullable
    private ByteArrayInputStream unpackPart(IcRegionCodec.SegPart part, int wanted) throws IOException {
        final byte[] slab;
        final int[] at = new int[CHUNK_COUNT];
        final BitSet need;
        synchronized (part) { // one thread unpacks, others wait for its result; other pieces are not blocked
            int total = 0;
            lock.readLock().lock();
            try {
                if (!loaded || !segParts.contains(part)) return null;
                need = (BitSet) part.members.clone();
                need.and(inSegment);
                for (int i = need.nextSetBit(0); i >= 0; i = need.nextSetBit(i + 1)) {
                    if (frames[i] != null || chunkData[i] != null) { need.clear(i); continue; }
                    at[i] = total;
                    total += part.sizes[i];
                }
            } finally {
                lock.readLock().unlock();
            }
            if (need.isEmpty() || (wanted >= 0 && !need.get(wanted))) return null;

            long startNs = System.nanoTime();
            slab = new byte[total];
            part.unpack((i, a, off, n) -> {
                if (!need.get(i)) return;
                if (n != part.sizes[i]) throw new IOException("segment chunk " + i + " has wrong size");
                System.arraycopy(a, off, slab, at[i], n);
            });
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            int threshold = IntercoolerConfig.getSlowIoThresholdMs();
            if (wanted >= 0 && threshold >= 0 && elapsedMs > threshold) {
                IntercoolerRuntime.LOGGER.warn("[Intercooler] Slow cold unpack: {} took {}ms for {} chunks, {}KB "
                                + "(threshold {}ms).\n{}", path.getFileName(), elapsedMs, need.cardinality(), total / 1024L,
                        threshold, diagnosticContext());
            }

            lock.writeLock().lock();
            try {
                if (loaded && segParts.contains(part)) {
                    fixRegionDict();
                    for (int i = need.nextSetBit(0); i >= 0; i = need.nextSetBit(i + 1)) {
                        if (inSegment.get(i) && frames[i] == null && chunkData[i] == null) {
                            setRaw(i, slab, at[i], part.sizes[i]);
                        }
                    }
                }
            } finally {
                lock.writeLock().unlock();
            }
        }
        RegionPacker.submit(this);
        if (wanted < 0) return null;
        if (PlayerProximity.isNear(dimensionRoot, regionX, regionZ)) prefetchAround(part);
        return new ByteArrayInputStream(slab, at[wanted], part.sizes[wanted]);
    }

    /** Players walk on into the pieces next to this one, so unpack those before they are asked for. */
    private void prefetchAround(IcRegionCodec.SegPart part) {
        List<IcRegionCodec.SegPart> parts = segParts;
        int at = parts.indexOf(part);
        for (int i : new int[]{at + 1, at - 1}) {
            if (at < 0 || i < 0 || i >= parts.size()) continue;
            IcRegionCodec.SegPart next = parts.get(i);
            RegionPacker.prefetch(next.memberRaw, () -> {
                try {
                    unpackPart(next, -1);
                } catch (IOException e) {
                    // The real read reports it if the chunk is ever needed.
                    IntercoolerRuntime.LOGGER.debug("[Intercooler] Prefetch in {} failed: {}", path.getFileName(), e.toString());
                }
            });
        }
    }

    /**
     * Packs every chunk that is only held unpacked, then drops the unpacked bytes. The work
     * happens outside the lock; a chunk rewritten meanwhile keeps its new bytes.
     */
    void packWaiting() throws IOException {
        final int[] idx = new int[PACK_BATCH];
        final byte[][] data = new byte[PACK_BATCH][];
        final int[] off = new int[PACK_BATCH];
        final int[] len = new int[PACK_BATCH];
        final int[] version = new int[PACK_BATCH];
        while (rawBytes > 0L) {
            int n = 0;
            final IcDictionaries.Dict dict;
            lock.readLock().lock();
            try {
                dict = regionDict;
                for (int i = 0; i < CHUNK_COUNT && n < PACK_BATCH; i++) {
                    if (chunkData[i] == null) continue;
                    idx[n] = i;
                    data[n] = chunkData[i];
                    off[n] = chunkOffsets[i];
                    len[n] = chunkSizes[i];
                    version[n++] = chunkVersion[i];
                }
            } finally {
                lock.readLock().unlock();
            }
            if (n == 0) return;
            int level = Math.max(1, Math.min(21, IntercoolerRuntime.currentLiveCompressionLevel()));
            byte[][] packed = new byte[n][];
            for (int k = 0; k < n; k++) {
                packed[k] = IcRegionCodec.packFrame(dict, level, data[k], off[k], len[k]);
                data[k] = null;
            }
            lock.writeLock().lock();
            try {
                for (int k = 0; k < n; k++) adoptFrame(idx[k], version[k], dict, packed[k]);
            } finally {
                lock.writeLock().unlock();
            }
        }
    }

    /** Swaps a chunk's unpacked bytes for its frame, unless the chunk changed. Caller holds the write lock. */
    private void adoptFrame(int idx, int version, @Nullable IcDictionaries.Dict dict, byte[] frame) {
        if (!loaded || chunkVersion[idx] != version || regionDict != dict) return;
        if (frames[idx] == null) setFrame(idx, frame);
        setRaw(idx, null, 0, 0);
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
        openWrites.incrementAndGet(); // until close(): the region must not be unloaded in between
        try {
            loadIfNeeded();
            markAccessed();
            return new ChunkWriteOutputStream(this, indexOf(pos), Math.max(hint, MIN_CHUNK_WRITE_CAPACITY));
        } catch (IOException | RuntimeException | Error e) {
            openWrites.decrementAndGet();
            throw e;
        }
    }

    void writeChunkBytes(ChunkPos pos, byte[] data, int length) throws IOException {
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
        final HotSnapshot hotSnap;

        lock.writeLock().lock();
        try {
            if (!dirty) return; // double-check after lock
            hotSnap = new HotSnapshot(this);
            flushing = true;
            dirty = false;
        } finally {
            lock.writeLock().unlock();
        }

        try {
            boolean ioOk = false;
            try {
                long snapshotNs = System.nanoTime() - snapshotStartNs;
                writeToDisk(hotSnap, snapshotNs, compressionLevelOverride);
                adoptFlushed(hotSnap);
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

    /** Private copy of a region's state for one flush. */
    private static final class HotSnapshot {
        final byte[][] data;
        final int[] sizes;
        final int[] offsets;
        final int[] timestamps;
        final byte[][] frames;
        final BitSet inSegment;
        /** The segment members before {@link #encode}, which may drop some from {@link #inSegment}. */
        final BitSet inSegmentBefore;
        final List<IcRegionCodec.SegPart> parts;
        List<IcRegionCodec.SegPart> keptParts;
        final boolean lightStripped;
        final IcDictionaries.Dict dict;
        final int[] versions;
        final long newestTimestamp;
        final int chunkCount;
        final long totalBytes;

        /** Caller holds the region's write lock. */
        HotSnapshot(LinearRegionFile r) {
            r.fixRegionDict();
            data = r.chunkData.clone();
            sizes = r.chunkSizes.clone();
            offsets = r.chunkOffsets.clone();
            timestamps = r.timestamps.clone();
            frames = r.frames.clone();
            inSegment = (BitSet) r.inSegment.clone();
            inSegmentBefore = (BitSet) r.inSegment.clone();
            parts = r.segParts;
            lightStripped = r.segLightStripped;
            dict = r.regionDict;
            versions = r.chunkVersion.clone();
            newestTimestamp = r.newestTimestamp;
            chunkCount = r.chunkCount;
            totalBytes = r.totalDataBytes;
        }

        IcRegionCodec.HotResult encode(int level) throws IOException {
            IcRegionCodec.HotResult result = IcRegionCodec.encodeHot(sizes, timestamps, new IcRegionCodec.ChunkBytes() {
                @Override public byte[] array(int idx) { return data[idx]; }
                @Override public int offset(int idx) { return offsets[idx]; }
            }, frames, inSegment, parts, lightStripped, dict, level);
            keptParts = result.parts();
            return result;
        }
    }

    /** Keeps what a finished flush packed, unless a chunk changed meanwhile. */
    private void adoptFlushed(HotSnapshot snap) {
        lock.writeLock().lock();
        try {
            if (segParts != snap.parts) return; // unloaded and loaded again
            for (int i = 0; i < CHUNK_COUNT; i++) {
                if (chunkVersion[i] != snap.versions[i]) continue;
                if (snap.frames[i] != null) adoptFrame(i, snap.versions[i], snap.dict, snap.frames[i]);
                if (snap.inSegmentBefore.get(i) && !snap.inSegment.get(i)) inSegment.clear(i);
            }
            if (snap.keptParts.size() != snap.parts.size()) setSegParts(snap.keptParts);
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
            clearContents();
            loaded = false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Heap this region holds right now. O(1), backed by running counters. */
    public long estimateRamBytes() {
        return residentBytesEstimate();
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
    private void writeToDisk(HotSnapshot snap, long snapshotNs, @Nullable Integer compressionLevelOverride)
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

        int bodySize = INNER_HEADER_SIZE + (int) snap.totalBytes;
        long buildNs = 0L;

        // Intercooler hot encode: only chunks without a cached frame are
        // compressed (each on its own), the cold segment is copied as is.
        long compressStartNs = System.nanoTime();
        byte[] payload = snap.encode(compressionLevel).payload();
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
        outBuf.putLong(snap.newestTimestamp);
        outBuf.put(CompressionAlgorithm.encodeZstd(Math.max(1, Math.min(21, compressionLevel))));
        outBuf.putShort((short) snap.chunkCount);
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
                    snap.chunkCount, bodySize / 1024L, compLen / 1024L,
                    String.format(java.util.Locale.ROOT, "%.1f", savedPct),
                    compressionLevel,
                    String.format(java.util.Locale.ROOT, "%.2f", throughputMBs),
                    buildNs / 1_000_000L, compressNs / 1_000_000L, writeNs / 1_000_000L,
                    syncNs / 1_000_000L, renameNs / 1_000_000L, dsync,
                    diagnosticContext());
        }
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
        writeBackup(linearPath, backupPathFor(linearPath), backupAlgorithm);
    }

    /**
     * Backs up one region file. An Intercooler file is copied as it is: it is already packed
     * chunk by chunk, and packing a tall region again at level 22 took a core for up to a
     * minute and hundreds of megabytes of heap for every region a player visited.
     */
    private static void writeBackup(Path src, Path bak, CompressionAlgorithm.Algorithm algorithm) throws IOException {
        if (algorithm == CompressionAlgorithm.Algorithm.ZSTD) {
            byte[] file = Files.readAllBytes(src);
            if (file.length > 8 && file[8] == IcRegionCodec.IC_VERSION) {
                Files.createDirectories(bak.getParent());
                AtomicFiles.replace(bak.resolveSibling(bak.getFileName() + ".recompress.wip"), bak, file, 0, file.length);
                return;
            }
        }
        IdleRecompressor.recompressFileTo(src, bak, algorithm, resolveBackupTargetLevelOrQuality(algorithm), true);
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
                    writeBackup(src, bak, algorithm);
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
                    writeBackup(src, bak, algorithm);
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

    /** Caller holds the write lock. */
    private LoadValidationResult loadValidatedEncodedLinearFile(Path src, EncodedLinearFile encoded) throws IOException {
        long verifyNs = verifyEncodedLinearFile(src, encoded);
        if (encoded.version == IcRegionCodec.IC_VERSION) return loadPacked(src, encoded, verifyNs);

        // A classic .linear file is one solid block: unpack it all, RegionPacker makes the frames.
        DecompressedBody decompressed = decompressEncodedLinearFile(src, encoded);
        byte[] body = decompressed.bytes;
        if (body.length < INNER_HEADER_SIZE) {
            throw new IOException("[Intercooler] Decompressed body too short in: " + src);
        }

        long parseStartNs = System.nanoTime();
        int[] sizes = new int[CHUNK_COUNT];
        int[] stamps = new int[CHUNK_COUNT];
        int[] offsets = new int[CHUNK_COUNT];
        int headerPos = 0;
        long offset = INNER_HEADER_SIZE;
        for (int i = 0; i < CHUNK_COUNT; i++) {
            sizes[i] = readIntBigEndian(body, headerPos);
            stamps[i] = readIntBigEndian(body, headerPos + 4);
            headerPos += 8;
            if (sizes[i] < 0) {
                throw new IOException("[Intercooler] Negative chunk size in: " + src + " at local index " + i);
            }
            offsets[i] = (int) offset;
            offset += sizes[i];
        }
        if (offset != body.length) {
            throw new IOException("[Intercooler] Inner size mismatch in: " + src
                    + " (expected " + offset + ", got " + body.length + ")");
        }
        checkChunkCount(src, encoded, sizes);

        clearContents();
        fixRegionDict();
        for (int i = 0; i < CHUNK_COUNT; i++) {
            if (sizes[i] > 0) setRaw(i, body, offsets[i], sizes[i]);
        }
        adoptTable(encoded, sizes, stamps);
        return new LoadValidationResult(verifyNs, decompressed.elapsedNs, System.nanoTime() - parseStartNs, body.length);
    }

    /** Intercooler files are taken over as they are: chunks are unpacked when they are read. */
    private LoadValidationResult loadPacked(Path src, EncodedLinearFile encoded, long verifyNs) throws IOException {
        long parseStartNs = System.nanoTime();
        IcRegionCodec.Parsed ic;
        try {
            ic = IcRegionCodec.parse(encoded.compressedBody, encoded.compressedBodyLength);
        } catch (IOException | RuntimeException e) {
            throw new IOException("[Intercooler] Could not decode " + src.getFileName() + ": " + e.getMessage(), e);
        }
        checkChunkCount(src, encoded, ic.sizes);

        clearContents();
        boolean hasFrames = false;
        for (int i = 0; i < CHUNK_COUNT; i++) {
            if (ic.frames[i] == null) continue;
            setFrame(i, ic.frames[i]);
            hasFrames = true;
        }
        if (hasFrames) {
            regionDict = ic.dict;
            regionDictFixed = true;
        } else {
            fixRegionDict();
        }
        inSegment.or(ic.inSegment);
        setSegParts(ic.parts);
        segLightStripped = ic.segment != null && ic.segment.lightStripped();
        adoptTable(encoded, ic.sizes, ic.timestamps);
        return new LoadValidationResult(verifyNs, 0L, System.nanoTime() - parseStartNs,
                (int) Math.min(Integer.MAX_VALUE, INNER_HEADER_SIZE + ic.totalRaw));
    }

    private static void checkChunkCount(Path src, EncodedLinearFile encoded, int[] sizes) throws IOException {
        int count = 0;
        for (int size : sizes) if (size > 0) count++;
        if (count != encoded.chunkCount) {
            throw new IOException("[Intercooler] Chunk count mismatch in: " + src
                    + " (header says " + encoded.chunkCount + ", counted " + count + ")");
        }
    }

    private void adoptTable(EncodedLinearFile encoded, int[] sizes, int[] stamps) {
        System.arraycopy(sizes, 0, chunkSizes, 0, CHUNK_COUNT);
        System.arraycopy(stamps, 0, timestamps, 0, CHUNK_COUNT);
        newestTimestamp = encoded.newestTimestamp;
        chunkCount = encoded.chunkCount;
        long total = 0L;
        for (int size : sizes) total += size;
        totalDataBytes = total;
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

    /** Reads a region file and checks its signatures and checksum. The bytes live in a buffer this thread reuses. */
    static EncodedLinearFile readVerified(Path src) throws IOException {
        EncodedLinearFile encoded = readEncodedLinearFile(src);
        verifyEncodedLinearFile(src, encoded);
        return encoded;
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

    private void commitChunkBytes(int idx, byte[] newData, int newLen) throws IOException {
        if (newLen < 0 || newLen > newData.length) {
            throw new IllegalArgumentException("chunk length out of bounds: " + newLen + " / " + newData.length);
        }

        byte[] ownedData = compactDirectBufferIfNeeded(newData, newLen);
        int ts = (int) (stateNowMs() / 1000L);

        while (true) {
            loadIfNeeded();
            lock.writeLock().lock();
            try {
                // Never add a chunk to an unloaded region: the next flush would write a file
                // that holds this chunk and none of the others.
                if (!loaded) continue;
                fixRegionDict();
                int oldLen = chunkLength(idx);
                setRaw(idx, newLen == 0 ? null : ownedData, 0, newLen);
                chunkSizes[idx] = newLen;
                timestamps[idx] = newLen == 0 ? 0 : ts;
                if (newLen > 0 && ts > newestTimestamp) newestTimestamp = ts;

                if (oldLen == 0 && newLen > 0) chunkCount++;
                else if (oldLen > 0 && newLen == 0) chunkCount--;
                totalDataBytes += newLen - oldLen;

                noteBackupChange(idx, oldLen, newLen);
                markDirtyNow();
                break;
            } finally {
                lock.writeLock().unlock();
            }
        }
        RegionPacker.submit(this);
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
            try {
                owner.commitChunkBytes(chunkIndex, buffer, count);
            } finally {
                owner.openWrites.decrementAndGet();
                buffer = EMPTY_BYTES;
            }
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
