package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.HeapGauge;
import com.ryanmichalak.intercooler.IntercoolerRuntime;
import com.ryanmichalak.intercooler.IntercoolerStats;
import com.ryanmichalak.intercooler.StoragePolicyManager;
import com.ryanmichalak.intercooler.config.IntercoolerConfig;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * Recompresses .linear files at a higher Zstd level when the server has been
 * idle (no chunk I/O) for a configurable period, or on manual command.
 *
 * Two modes:
 *  AUTO   - daemon thread detects idleness; stops immediately if IO resumes.
 *  MANUAL - /intercooler afk-compress start; runs until all files done or stopped.
 *
 * Each recompression is an atomic .recompress.wip -> rename, identical safety
 * guarantees as normal region writes. Leftover .recompress.wip files are
 * cleaned up by IntercoolerRuntime.onServerStarting() — they are never promoted
 * because they use a distinct extension, unlike live .linear.wip files.
 *
 * Only unstable open files are skipped — regions that are dirty or currently
 * flushing may change on disk at any moment. Clean cached regions remain
 * eligible for recompression. The recompressor re-checks region stability
 * immediately before writing to close the window between scan and write.
 */
public final class IdleRecompressor {

    private IdleRecompressor() {}

    private static final long LINEAR_SIGNATURE = 0xc3ff13183cca9d9aL;
    private static final ThreadLocal<CRC32> TL_CRC32 = ThreadLocal.withInitial(CRC32::new);

    /** Zstd level used during idle/AFK recompression. */
    public static final int  TARGET_LEVEL      = 22;
    /**
     * Slice size for ultra-level (backup / idle recompress) zstd compression. One-shot compress pins the
     * source and destination arrays in a JNI critical section for the WHOLE call, which at level 22 is
     * many seconds, and the JVM cannot run a GC while any thread is inside one. Everything that
     * allocates (render thread, server thread) stalls until it returns. Small slices release the
     * critical section about every 40ms and produce the same single zstd frame.
     */
    private static final int ULTRA_COMPRESS_SLICE_BYTES = 128 * 1024;
    /**
     * Per-thread reusable buffers for ultra-level recompression: [0] = decompressed region body,
     * [1] = compressed output. Without them every backup allocates two fresh ~20-46MB arrays, which
     * G1 treats as "humongous" objects and which trigger extra concurrent GC cycles with long pauses.
     * Only used when the caller passes reuseBuffers=true (the dedicated backup thread), so the
     * idle-recompress workers don't each hold ~90MB permanently.
     */
    private static final ThreadLocal<byte[][]> TL_RECOMPRESS_BUFS =
            ThreadLocal.withInitial(() -> new byte[2][]);
    /** Dimension folder this manual run is restricted to, or null for "all dimensions". */
    private static volatile Path MANUAL_DIMENSION_FILTER = null;
    /** Algorithm the currently-running manual recompression targets. */
    private static volatile CompressionAlgorithm.Algorithm MANUAL_ALGORITHM = CompressionAlgorithm.Algorithm.ZSTD;
    private static final long CHECK_INTERVAL_MS = 60L * 1_000L;  // poll every minute
    private static final long IO_NOTIFY_INTERVAL_MS = 250L;
    /** Pause between files - keeps disk load low during recompression. Full-speed runs skip it. */
    private static final long FILE_DELAY_MS     = 3_000L;
    /** Pause when JVM heap headroom falls below the configured safety threshold. */
    private static final long LOW_RAM_BACKOFF_MS = 3L * 60L * 1_000L;
    /** The same pause in a full-speed run, where the other jobs give their memory back within seconds. */
    private static final long LOW_RAM_BACKOFF_FAST_MS = 5_000L;
    private static final long DECISION_LOG_MIN_INTERVAL_MS = 5L * 60L * 1_000L;

    // Region folders registered as each RegionFileStorage opens.
    private static final Set<Path> KNOWN_FOLDERS = ConcurrentHashMap.newKeySet();

    /** Max heaps below this count as "small": one recompress worker and no persistent backup buffers. */
    private static final long SMALL_HEAP_BYTES = 1536L * 1024L * 1024L;
    private static final boolean SMALL_HEAP = Runtime.getRuntime().maxMemory() < SMALL_HEAP_BYTES;
    /** Most region files packed at once at the normal pace (config coldThreads picks 1 or 2). */
    private static final int NORMAL_MAX_THREADS = SMALL_HEAP ? 1 : 2;
    /** Hard cap for full-speed runs. */
    private static final int FULL_SPEED_MAX_THREADS = 32;

    private static volatile ExecutorService recompressExecutor = createRecompressExecutor();
    private static final ColdGate GATE = new ColdGate();
    /** Lowered when a job of the current full-speed run did not fit in memory. */
    private static volatile int fullSpeedCeiling = FULL_SPEED_MAX_THREADS;

    /**
     * True while a run somebody started by hand has the server to itself: nobody online and
     * no pregeneration running. Such a run does not pause between files and uses most CPU
     * cores. Checked again for every file, so the run slows down as soon as a player joins.
     */
    static boolean isFullSpeed() {
        return IS_MANUAL.get() && !com.ryanmichalak.intercooler.PlayerProximity.anyPlayerOnline()
                && !DHPregenMonitor.isPregenActive();
    }

    /** Region files that may be packed at once right now. */
    static int threadLimit() {
        if (!isFullSpeed()) return Math.max(1, Math.min(NORMAL_MAX_THREADS, IntercoolerConfig.getColdThreads()));
        return Math.max(1, Math.min(fullSpeedCeiling, fullSpeedThreads(IntercoolerConfig.getColdFullSpeedThreads(),
                Runtime.getRuntime().availableProcessors(), SMALL_HEAP)));
    }

    /** Config value, or one less than the CPU has cores when it is 0 (automatic). */
    static int fullSpeedThreads(int configured, int cores, boolean smallHeap) {
        if (smallHeap) return 1;
        return Math.max(1, Math.min(FULL_SPEED_MAX_THREADS, configured > 0 ? configured : cores - 1));
    }

    private static ExecutorService createRecompressExecutor() {
        // GATE limits how many jobs run; idle threads end after a while, which frees their read buffers.
        ThreadPoolExecutor pool = new ThreadPoolExecutor(FULL_SPEED_MAX_THREADS, FULL_SPEED_MAX_THREADS,
                30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "intercooler-cold-worker");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY + 1);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static synchronized ExecutorService getRecompressExecutor() {
        if (recompressExecutor == null || recompressExecutor.isShutdown() || recompressExecutor.isTerminated()) {
            recompressExecutor = createRecompressExecutor();
        }
        return recompressExecutor;
    }

    // Idle detection.
    private static final AtomicLong    LAST_IO_MS = new AtomicLong(System.currentTimeMillis());
    private static final AtomicBoolean RUNNING    = new AtomicBoolean(false);
    private static final AtomicBoolean IS_MANUAL  = new AtomicBoolean(false);
    /** Auto run started while players are online: chunk I/O does not stop it. */
    private static final AtomicBoolean IS_BACKGROUND = new AtomicBoolean(false);
    /** Chunks within this many chunks of a player stay hot in the current run; -1 packs everything. */
    private static volatile int runKeepHotRadius = -1;
    /** Receives the completion summary of a /intercooler cold run (null otherwise). */
    private static volatile java.util.function.Consumer<String> runReporter = null;
    private static volatile long lastBackgroundRunEndMs = 0L;
    /** Minimum gap between two background (players online) runs. */
    private static final long BACKGROUND_RUN_INTERVAL_MS = 10L * 60L * 1_000L;
    /** Background runs start only below this tick strain, and stop above BACKGROUND_STOP_TICK_STRAIN. */
    private static final double BACKGROUND_START_TICK_STRAIN = 0.50D;
    private static final double BACKGROUND_STOP_TICK_STRAIN = 0.75D;
    /** Wait before the one retry of regions that were being saved during a /intercooler cold run. */
    private static final long UNSTABLE_RETRY_DELAY_MS = 15_000L;
    private static volatile Thread     DETECTOR   = null;
    private static volatile Thread     WORKER     = null;

    // Stats - reset at the start of each new run.
    private static final AtomicInteger FILES_SCANNED      = new AtomicInteger(0);
    private static final AtomicInteger FILES_RECOMPRESSED = new AtomicInteger(0);
    private static final AtomicInteger FILES_ALREADY_OPTIMAL = new AtomicInteger(0);
    private static final AtomicInteger FILES_UNSTABLE_SKIPPED = new AtomicInteger(0);
    private static final AtomicInteger FILES_NO_SIZE_GAIN = new AtomicInteger(0);
    private static final AtomicInteger FILES_FAILED = new AtomicInteger(0);
    private static final AtomicInteger LOW_RAM_PAUSES = new AtomicInteger(0);
    private static final AtomicInteger LOW_MEMORY_SKIPS = new AtomicInteger(0);
    private static final AtomicInteger FILES_NOTHING_TO_DO = new AtomicInteger(0);
    private static final AtomicInteger FILES_RECENTLY_WRITTEN = new AtomicInteger(0);
    private static final AtomicLong    CHUNKS_PACKED = new AtomicLong(0);
    private static final AtomicLong    CHUNKS_KEPT_HOT = new AtomicLong(0);
    private static final java.util.Queue<Path> UNSTABLE_FILES = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** Files of a full-speed run that did not fit in memory next to the others; tried again one at a time. */
    private static final java.util.Queue<Path> LOW_MEMORY_FILES = new java.util.concurrent.ConcurrentLinkedQueue<>();
    // Progress of a manual run, in bytes of region files that need packing (0 = unknown).
    private static final AtomicLong    BYTES_TO_DO        = new AtomicLong(0);
    private static final AtomicLong    BYTES_DONE         = new AtomicLong(0);
    private static final AtomicInteger FILES_TO_DO        = new AtomicInteger(0);
    private static volatile long       progressStartNs    = 0L;
    /** Set when a cold job ran out of memory; the run stops and auto runs wait a while. */
    private static volatile long outOfMemoryBackoffUntilMs = 0L;
    private static final long OOM_BACKOFF_MS = 30L * 60L * 1_000L;
    private static final AtomicLong    BYTES_SAVED        = new AtomicLong(0);
    private static final AtomicLong    LAST_DECISION_LOG_MS = new AtomicLong(0L);
    private static volatile long       lastDecisionAtMs = 0L;
    private static volatile String     lastDecisionSummary = "none";
    private static volatile String     lastDecisionDetail = "none";

    /** Human-readable description of the current/most recent run's target, e.g. "zstd level 22" or "brotli quality 11". */
    private static volatile String lastTargetDescription = "none";

    public static String lastTargetDescription() { return lastTargetDescription; }

    enum RecompressOutcome {
        UPGRADED,
        ALREADY_OPTIMAL,
        UNSTABLE_SKIPPED,
        NO_SIZE_GAIN,
        LOW_MEMORY_SKIPPED
    }

    record RecompressResult(RecompressOutcome outcome, long bytesSaved) {}

    // -------------------------------------------------------------------------
    // Called from RegionFileStorageMixin
    // -------------------------------------------------------------------------

    public static void registerFolder(Path folder) {
        if (folder == null) return;
        KNOWN_FOLDERS.add(folder.toAbsolutePath().normalize());
    }

    /**
     * Must be called on every chunk read and write.
     * Resets the idle timer; stops the auto-mode worker if it is running
     * (manual mode is unaffected — it runs until explicitly stopped).
     */
    public static void notifyIO() {
        long nowMs = System.currentTimeMillis();
        if (RUNNING.get() && !IS_MANUAL.get() && !IS_BACKGROUND.get()) {
            LAST_IO_MS.set(nowMs);
            interruptWorker();
            return;
        }
        long lastIoMs = LAST_IO_MS.get();
        if (nowMs - lastIoMs >= IO_NOTIFY_INTERVAL_MS) {
            LAST_IO_MS.lazySet(nowMs);
            StoragePolicyManager.noteChunkIo();
        }
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    /** Starts the daemon thread that watches for idleness. Call once at mod init. */
    public static void startAutoDetector() {
        LAST_IO_MS.set(System.currentTimeMillis());
        if (SMALL_HEAP) {
            IntercoolerRuntime.LOGGER.info("[Intercooler] Small heap detected ({} MB max) - using one recompression worker and no persistent backup buffers.",
                    Runtime.getRuntime().maxMemory() / (1024L * 1024L));
        }
        Thread existing = DETECTOR;
        if (existing != null && existing.isAlive()) return;

        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(CHECK_INTERVAL_MS);
                } catch (InterruptedException e) {
                    break;
                }
                if (!IntercoolerConfig.isAutoRecompressEnabled()) continue;
                if (RUNNING.get()) continue;
                long idleMs = System.currentTimeMillis() - LAST_IO_MS.get();
                if (System.currentTimeMillis() < outOfMemoryBackoffUntilMs) continue;
                if (idleMs >= idleThresholdMs() && StoragePolicyManager.maintenanceBudgetFiles() > 0) {
                    IntercoolerRuntime.LOGGER.info(
                            "[Intercooler] Server idle for {} min - starting background recompression.",
                            idleMs / 60_000L);
                    runKeepHotRadius = IntercoolerConfig.getColdKeepHotRadius();
                    runReporter = null;
                    startWorker(false, false);
                } else if (shouldStartBackgroundRun()) {
                    IntercoolerRuntime.LOGGER.info("[Intercooler] Players online - packing quiet regions cold in the "
                            + "background (chunks within {} of a player stay hot).", IntercoolerConfig.getColdKeepHotRadius());
                    runKeepHotRadius = IntercoolerConfig.getColdKeepHotRadius();
                    runReporter = null;
                    startWorker(false, true);
                }
            }
            DETECTOR = null;
        }, "lr-idle-detector");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY + 1);
        DETECTOR = t;
        t.start();
    }

    /**
     * Returns false if already running.
     *
     * @param algorithm       which algorithm this manual run recompresses to.
     * @param dimensionFilter if non-null, only region/poi/entities folders under this
     *                        dimension's storage root are processed; null means every
     *                        registered folder (all dimensions), matching today's behavior.
     */
    public static boolean startManual(CompressionAlgorithm.Algorithm algorithm, Path dimensionFilter) {
        if (RUNNING.get()) return false;
        MANUAL_ALGORITHM = algorithm;
        MANUAL_DIMENSION_FILTER = dimensionFilter;
        runKeepHotRadius = -1;
        runReporter = null;
        return startWorker(true, false);
    }

    /**
     * /intercooler cold: packs every chunk farther than {@code keepHotRadius} chunks
     * from all online players into the cold tier, in every dimension. Chunks near a
     * player stay hot frames in the same file. {@code reporter} gets the summary.
     */
    public static boolean startColdPass(int keepHotRadius, Path dimensionFilter,
                                        java.util.function.Consumer<String> reporter) {
        if (RUNNING.get()) return false;
        MANUAL_ALGORITHM = CompressionAlgorithm.Algorithm.ZSTD;
        MANUAL_DIMENSION_FILTER = dimensionFilter;
        runKeepHotRadius = Math.max(0, keepHotRadius);
        runReporter = reporter;
        return startWorker(true, false);
    }

    /** Players online, background packing allowed, the game not struggling, and the last run long enough ago. */
    private static boolean shouldStartBackgroundRun() {
        if (!IntercoolerConfig.isColdWhilePlaying()) return false;
        if (!com.ryanmichalak.intercooler.PlayerProximity.anyPlayerOnline()) return false;
        if (DHPregenMonitor.isPregenActive()) return false;
        if (System.currentTimeMillis() - lastBackgroundRunEndMs < BACKGROUND_RUN_INTERVAL_MS) return false;
        return StoragePolicyManager.tickStrain() < BACKGROUND_START_TICK_STRAIN;
    }

    public static void stopManual() {
        IS_MANUAL.set(false);
        interruptWorker();
    }

    public static void shutdown() {
        Thread detector = DETECTOR;
        if (detector != null) detector.interrupt();
        interruptWorker();
        ExecutorService executor = recompressExecutor;
        if (executor != null) {
            executor.shutdownNow();
        }
        KNOWN_FOLDERS.clear();
    }

    public static boolean isRunning()         { return RUNNING.get(); }
    public static boolean isManual()          { return IS_MANUAL.get(); }
    public static boolean isBackground()      { return IS_BACKGROUND.get(); }
    public static int     keepHotRadius()     { return runKeepHotRadius; }
    public static long    chunksPacked()      { return CHUNKS_PACKED.get(); }
    public static long    chunksKeptHot()     { return CHUNKS_KEPT_HOT.get(); }
    public static int     filesNothingToDo()  { return FILES_NOTHING_TO_DO.get(); }
    public static int     filesLowMemorySkipped() { return LOW_MEMORY_SKIPS.get(); }
    public static boolean isAutoEnabled()     { return IntercoolerConfig.isAutoRecompressEnabled(); }
    public static int     filesScanned()      { return FILES_SCANNED.get(); }
    public static int     filesRecompressed() { return FILES_RECOMPRESSED.get(); }
    public static int     filesAlreadyOptimal() { return FILES_ALREADY_OPTIMAL.get(); }
    public static int     filesUnstableSkipped() { return FILES_UNSTABLE_SKIPPED.get(); }
    public static int     lowRamPauses()      { return LOW_RAM_PAUSES.get(); }
    /** Region files being packed right now. */
    public static int     activeJobs()        { return GATE.running(); }
    /** Region files the current manual run set out to pack, 0 if not known. */
    public static int     filesToDo()         { return FILES_TO_DO.get(); }
    /** Percent of the bytes the current manual run has worked through, -1 if not known. */
    public static int     progressPercent()   {
        long total = BYTES_TO_DO.get();
        return total <= 0L ? -1 : (int) Math.min(100L, BYTES_DONE.get() * 100L / total);
    }
    /** Estimated time left of the current manual run, -1 while there is too little to go on. */
    public static long    remainingMs()       {
        return remainingMs(BYTES_DONE.get(), BYTES_TO_DO.get(), (System.nanoTime() - progressStartNs) / 1_000_000L);
    }
    static long remainingMs(long done, long total, long elapsedMs) {
        if (total <= 0L || done <= 0L || done < total / 20L || elapsedMs < 15_000L) return -1L;
        return (long) (elapsedMs * ((double) Math.max(0L, total - done) / done));
    }
    public static long    idleThresholdMs()   { return IntercoolerConfig.getIdleThresholdMinutes() * 60_000L; }
    public static long    idleRemainingMs() {
        if (!IntercoolerConfig.isAutoRecompressEnabled()) return 0L;
        long remaining = idleThresholdMs() - (System.currentTimeMillis() - LAST_IO_MS.get());
        return Math.max(0L, remaining);
    }
    public static long    bytesSaved()        { return BYTES_SAVED.get(); }
    public static long    lastDecisionAtMs()  { return lastDecisionAtMs; }
    public static String  lastDecisionSummary() { return lastDecisionSummary; }
    public static String  lastDecisionDetail() { return lastDecisionDetail; }

    // -------------------------------------------------------------------------
    // Worker
    // -------------------------------------------------------------------------

    private static boolean startWorker(boolean manual, boolean background) {
        if (!RUNNING.compareAndSet(false, true)) return false;
        resetStats();
        IS_MANUAL.set(manual);
        IS_BACKGROUND.set(background);
        Thread t = new Thread(() -> {
            try {
                doRecompression();
            } finally {
                if (IS_BACKGROUND.get()) lastBackgroundRunEndMs = System.currentTimeMillis();
                RUNNING.set(false);
                IS_MANUAL.set(false);
                IS_BACKGROUND.set(false);
                WORKER = null;
                logCompletion();
            }
        }, "lr-recompressor");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY + 1);
        WORKER = t;
        t.start();
        return true;
    }

    private static void resetStats() {
        FILES_SCANNED.set(0);
        FILES_RECOMPRESSED.set(0);
        FILES_ALREADY_OPTIMAL.set(0);
        FILES_UNSTABLE_SKIPPED.set(0);
        FILES_NO_SIZE_GAIN.set(0);
        FILES_FAILED.set(0);
        LOW_RAM_PAUSES.set(0);
        LOW_MEMORY_SKIPS.set(0);
        LOW_MEMORY_LOGGED.set(false);
        FILES_NOTHING_TO_DO.set(0);
        FILES_RECENTLY_WRITTEN.set(0);
        CHUNKS_PACKED.set(0);
        CHUNKS_KEPT_HOT.set(0);
        UNSTABLE_FILES.clear();
        LOW_MEMORY_FILES.clear();
        fullSpeedCeiling = FULL_SPEED_MAX_THREADS;
        BYTES_TO_DO.set(0);
        BYTES_DONE.set(0);
        FILES_TO_DO.set(0);
        BYTES_SAVED.set(0);
        LAST_DECISION_LOG_MS.set(0L);
        lastDecisionAtMs = 0L;
        lastDecisionSummary = "none";
        lastDecisionDetail = "none";
    }

    private static void logCompletion() {
        java.util.function.Consumer<String> reporter = runReporter;
        runReporter = null;
        int total = FILES_SCANNED.get() + FILES_NOTHING_TO_DO.get();
        if (total == 0) {
            IntercoolerRuntime.LOGGER.info("[Intercooler] Recompression done: no .linear files found.");
            if (reporter != null) reporter.accept("No .linear region files were found.");
            return;
        }

        StringBuilder msg = new StringBuilder("[Intercooler] Recompression done (target: ")
                .append(lastTargetDescription).append("): ")
                .append(FILES_RECOMPRESSED.get()).append(" upgraded, ")
                .append(FILES_ALREADY_OPTIMAL.get()).append(" already optimal, ")
                .append(FILES_UNSTABLE_SKIPPED.get()).append(" skipped (dirty/flushing)");

        int noGain = FILES_NO_SIZE_GAIN.get();
        if (noGain > 0) {
            msg.append(", ").append(noGain).append(" no size gain");
        }

        int failed = FILES_FAILED.get();
        if (failed > 0) {
            msg.append(", ").append(failed).append(" failed");
        }

        int lowMemSkips = LOW_MEMORY_SKIPS.get();
        if (lowMemSkips > 0) {
            msg.append(", ").append(lowMemSkips).append(" skipped for now (not enough free memory)");
        }

        int lowRamPauses = LOW_RAM_PAUSES.get();
        if (lowRamPauses > 0) {
            msg.append(", ").append(lowRamPauses).append(" low-RAM pauses");
        }

        int nothing = FILES_NOTHING_TO_DO.get();
        if (nothing > 0) {
            msg.append(", ").append(nothing).append(" had nothing left to pack");
        }
        int recent = FILES_RECENTLY_WRITTEN.get();
        if (recent > 0) {
            msg.append(", ").append(recent).append(" left for later (written recently)");
        }
        msg.append(", ").append(CHUNKS_PACKED.get()).append(" chunks packed cold");
        if (runKeepHotRadius >= 0) {
            msg.append(", ").append(CHUNKS_KEPT_HOT.get()).append(" kept hot near players (radius ")
                    .append(runKeepHotRadius).append(")");
        }
        msg.append(", ").append(BYTES_SAVED.get()).append(" bytes saved.");
        IntercoolerRuntime.LOGGER.info(msg.toString());
        if (reporter != null) {
            try {
                reporter.accept(msg.substring(msg.indexOf(": ") + 2));
            } catch (RuntimeException ignored) {
                // The player may have left; the log line above has the result.
            }
        }
    }

    private static void interruptWorker() {
        Thread w = WORKER;
        if (w != null) w.interrupt();
    }

    private static void doRecompression() {
        boolean manual = IS_MANUAL.get();
        CompressionAlgorithm.Algorithm targetAlgorithm = manual
                ? MANUAL_ALGORITHM
                : algorithmFromConfigValue(IntercoolerConfig.getIdleRecompressAlgorithm());
        int targetLevelOrQuality = targetAlgorithm == CompressionAlgorithm.Algorithm.BROTLI
                ? CompressionAlgorithm.BROTLI_QUALITY
                : CompressionAlgorithm.ZSTD_LEVEL;
        Path dimensionFilter = manual ? MANUAL_DIMENSION_FILTER : null;
        lastTargetDescription = targetAlgorithm == CompressionAlgorithm.Algorithm.BROTLI
                ? ("brotli quality " + targetLevelOrQuality)
                : ("zstd level " + IntercoolerConfig.getColdCompressionLevel());

        int budgetRemaining = manual ? Integer.MAX_VALUE : StoragePolicyManager.maintenanceBudgetFiles();
        if (!manual && !IS_BACKGROUND.get() && budgetRemaining <= 0) {
            noteDecision("maintenance deferred",
                    "budget=0 profile=" + StoragePolicyManager.debugSnapshot().loadProfile(), true);
            return;
        }
        final boolean background = IS_BACKGROUND.get();
        final int keepHotRadius = runKeepHotRadius;
        final int targetColdLevelByte = CompressionAlgorithm.encodeZstd(IntercoolerConfig.getColdCompressionLevel()) & 0xFF;
        final long quietMs = IntercoolerConfig.getColdRegionQuietMinutes() * 60_000L;
        if (manual) {
            measureWork(dimensionFilter, keepHotRadius, targetColdLevelByte);
            if (isFullSpeed()) {
                IntercoolerRuntime.LOGGER.info("[Intercooler] Nobody is online: packing at full speed, up to {} files at once, "
                        + "{} files ({} MB) to do.", threadLimit(), FILES_TO_DO.get(), HeapGauge.mb(BYTES_TO_DO.get()));
            }
        }
        for (Path folder : KNOWN_FOLDERS) {
            if (Thread.currentThread().isInterrupted()) return;
            if (!Files.isDirectory(folder)) continue;
            if (dimensionFilter != null && !folder.toAbsolutePath().normalize()
                    .startsWith(dimensionFilter.toAbsolutePath().normalize())) {
                continue;
            }

            Path[] files;
            try (Stream<Path> s = Files.list(folder)) {
                files = s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".linear"))
                        .toArray(Path[]::new);
            } catch (IOException e) {
                IntercoolerRuntime.LOGGER.warn("[Intercooler] Cannot list {}: {}",
                        folder.getFileName(), e.getMessage());
                continue;
            }
            Arrays.sort(files, Comparator.comparingDouble((Path p) -> StoragePolicyManager.recompressPriority(p))
                    .reversed());

            for (Path p : files) {
                if (Thread.currentThread().isInterrupted()) return;
                if (background && (StoragePolicyManager.tickStrain() >= BACKGROUND_STOP_TICK_STRAIN
                        || DHPregenMonitor.isPregenActive())) {
                    noteDecision("background cold pass paused", "the game is busy", true);
                    return;
                }
                // Cheap header check first: files with nothing left to pack cost no budget and no pause.
                BitSet keepHot = keepHotMaskFor(p, keepHotRadius);
                if (!needsColdWork(p, keepHot, targetColdLevelByte)) {
                    FILES_NOTHING_TO_DO.incrementAndGet();
                    continue;
                }
                if (background && quietMs > 0L && StoragePolicyManager.msSinceRegionWrite(p) < quietMs) {
                    FILES_RECENTLY_WRITTEN.incrementAndGet();
                    continue;
                }
                boolean budgeted = !manual && !background;
                if (budgeted && StoragePolicyManager.maintenanceBudgetFiles() <= 0) {
                    noteDecision("maintenance budget exhausted",
                            "folder=" + folder.getFileName(), true);
                    return;
                }
                if (budgeted && StoragePolicyManager.recompressPriority(p) <= 0.0D) {
                    noteDecision("no cold recompress candidates",
                            "folder=" + folder.getFileName(), false);
                    break;
                }
                if (budgeted && budgetRemaining <= 0) {
                    noteDecision("maintenance budget exhausted",
                            "folder=" + folder.getFileName(), true);
                    return;
                }
                if (budgeted) budgetRemaining--;
                if (!submitFile(p, targetAlgorithm, targetLevelOrQuality, keepHotRadius)) return;

                // Small pause between KICKING OFF files (not between completions) -
                // keeps disk/CPU load gentle for the people playing. With nobody online
                // there is nobody to be gentle to.
                if (isFullSpeed()) continue;
                try {
                    Thread.sleep(FILE_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        // Wait for all in-flight recompression tasks to finish, so logCompletion()'s
        // final stats reflect everything that actually ran, not just what was
        // submitted. Note: this only runs on the normal "scanned everything"
        // completion path - the various early `return`s above (budget exhausted,
        // interrupted) skip this and may report slightly stale stats, which is fine
        // since those paths mean "stop now", and the counters are cumulative and
        // will read correctly on the next status check regardless.
        if (!awaitInFlight()) return;

        // Files that did not fit in memory next to the others get the heap to themselves.
        if (!LOW_MEMORY_FILES.isEmpty()) {
            java.util.List<Path> retry = new java.util.ArrayList<>(LOW_MEMORY_FILES);
            LOW_MEMORY_FILES.clear();
            fullSpeedCeiling = 1;
            for (Path p : retry) {
                if (Thread.currentThread().isInterrupted()) return;
                LOW_MEMORY_SKIPS.decrementAndGet();
                FILES_SCANNED.decrementAndGet();
                if (!submitFile(p, targetAlgorithm, targetLevelOrQuality, keepHotRadius)) return;
            }
            if (!awaitInFlight()) return;
        }

        // A manual run retries, once, the regions that were being saved when it reached them.
        if (manual && !UNSTABLE_FILES.isEmpty()) {
            try {
                Thread.sleep(UNSTABLE_RETRY_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            java.util.List<Path> retry = new java.util.ArrayList<>(UNSTABLE_FILES);
            UNSTABLE_FILES.clear();
            FILES_UNSTABLE_SKIPPED.set(0);
            for (Path p : retry) {
                if (Thread.currentThread().isInterrupted()) return;
                if (!submitFile(p, targetAlgorithm, targetLevelOrQuality, keepHotRadius)) return;
            }
            awaitInFlight();
        }
    }

    /** Adds up the files a manual run will pack, for the progress line. Reads headers only. */
    private static void measureWork(Path dimensionFilter, int keepHotRadius, int targetColdLevelByte) {
        long bytes = 0L;
        int count = 0;
        for (Path folder : KNOWN_FOLDERS) {
            if (Thread.currentThread().isInterrupted()) return;
            if (!Files.isDirectory(folder)) continue;
            if (dimensionFilter != null && !folder.toAbsolutePath().normalize()
                    .startsWith(dimensionFilter.toAbsolutePath().normalize())) {
                continue;
            }
            try (Stream<Path> s = Files.list(folder)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    if (!p.getFileName().toString().endsWith(".linear") || !Files.isRegularFile(p)) continue;
                    if (!needsColdWork(p, keepHotMaskFor(p, keepHotRadius), targetColdLevelByte)) continue;
                    bytes += Files.size(p);
                    count++;
                }
            } catch (IOException | java.io.UncheckedIOException e) {
                IntercoolerRuntime.LOGGER.debug("[Intercooler] Cannot measure {}: {}", folder, e.toString());
            }
        }
        FILES_TO_DO.set(count);
        BYTES_TO_DO.set(bytes);
        progressStartNs = System.nanoTime();
    }

    /** Heap one file will roughly take while it is packed, from its header alone. */
    private static long estimateHeapNeed(Path file, long fileBytes) {
        long raw = fileBytes * 8L; // legacy files and unreadable headers
        try {
            RegionTierScanner.ChunkTable t = RegionTierScanner.chunkTable(file);
            if (t.ic()) raw = t.rawBytes();
        } catch (IOException ignored) {
            // The job itself reports files it cannot read.
        }
        return coldHeapNeed(raw, coldPartBudgetBytes()) + fileBytes;
    }

    private static boolean awaitInFlight() {
        try {
            GATE.awaitIdle();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Region-local chunks to keep hot for this file, or null (radius off, or no player near it). */
    static BitSet keepHotMaskFor(Path file, int radius) {
        if (radius < 0) return null;
        int[] rc = regionCoords(file);
        if (rc == null) return null;
        Path storage = file.toAbsolutePath().normalize().getParent();
        Path dimensionRoot = storage == null ? null : storage.getParent();
        return com.ryanmichalak.intercooler.PlayerProximity.keepHotMask(dimensionRoot, rc[0], rc[1], radius);
    }

    /** Parses r.X.Z.linear; null for any other name. */
    static int[] regionCoords(Path file) {
        String[] parts = file.getFileName().toString().split("\\.");
        if (parts.length != 4 || !parts[0].equals("r")) return null;
        try {
            return new int[]{Integer.parseInt(parts[1]), Integer.parseInt(parts[2])};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * True unless the file is already as cold as this run would make it: every hot
     * frame sits inside the keep-hot area and any fully cold file is at the target level.
     * Unreadable headers count as work, so the full path can deal with them.
     */
    static boolean needsColdWork(Path file, BitSet keepHot, int targetColdLevelByte) {
        RegionTierScanner.ChunkTable t;
        try {
            t = RegionTierScanner.chunkTable(file);
        } catch (IOException e) {
            return true;
        }
        if (!t.ic()) return true;
        BitSet hotOutside = (BitSet) t.hot().clone();
        if (keepHot != null) hotOutside.andNot(keepHot);
        if (!hotOutside.isEmpty()) return true;
        if (IS_MANUAL.get() && hasBigPieces(t)) return true;
        return t.hot().isEmpty() && !t.present().isEmpty()
                && t.tier() == IcRegionCodec.TIER_COLD && t.levelByte() < targetColdLevelByte;
    }

    /**
     * Cold files from before 1.2.0 hold up to 64 MB of chunks per piece, all of which must be
     * unpacked to load one chunk. Runs somebody started pack those again in small pieces.
     */
    static boolean hasBigPieces(RegionTierScanner.ChunkTable t) {
        return t.pieces() > 0 && t.rawBytes() / t.pieces() > 4L * Math.max(coldPartBudgetBytes(),
                t.rawBytes() / (IcRegionCodec.MAX_PARTS / 2));
    }

    private static boolean wantsSmallerPieces(Path path) {
        if (!IS_MANUAL.get()) return false;
        try {
            return hasBigPieces(RegionTierScanner.chunkTable(path));
        } catch (IOException e) {
            return false;
        }
    }

    /** Queues one file on the cold workers; false if the run was interrupted while waiting for a slot. */
    private static boolean submitFile(Path p, CompressionAlgorithm.Algorithm targetAlgorithm,
                                      int targetLevelOrQuality, int keepHotRadius) {
        long size = 0L;
        try {
            size = Files.size(p);
        } catch (IOException ignored) {
            // Gone since it was listed; the job below reports it.
        }
        final long fileBytes = size;
        final long need = estimateHeapNeed(p, fileBytes);
        try {
            GATE.acquire(IdleRecompressor::threadLimit, need, IdleRecompressor::coldUsableHeap);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        FILES_SCANNED.incrementAndGet();
        getRecompressExecutor().submit(() -> {
            try {
                RecompressResult result = recompressFile(p, targetAlgorithm, targetLevelOrQuality,
                        keepHotMaskFor(p, keepHotRadius));
                int encodedTargetLevel = targetAlgorithm == CompressionAlgorithm.Algorithm.BROTLI
                        ? (CompressionAlgorithm.encodeBrotli(targetLevelOrQuality) & 0xFF)
                        : (CompressionAlgorithm.encodeZstd(targetLevelOrQuality) & 0xFF);
                switch (result.outcome()) {
                    case UPGRADED -> {
                        BYTES_SAVED.addAndGet(result.bytesSaved());
                        FILES_RECOMPRESSED.incrementAndGet();
                        StoragePolicyManager.recordRegionRecompressed(p, encodedTargetLevel, result.bytesSaved());
                        IntercoolerRuntime.LOGGER.debug(
                                "[Intercooler] Recompressed {} - saved {} bytes.",
                                p.getFileName(), result.bytesSaved());
                    }
                    case ALREADY_OPTIMAL -> {
                        FILES_ALREADY_OPTIMAL.incrementAndGet();
                        StoragePolicyManager.recordRegionRecompressed(p, encodedTargetLevel, 0L);
                    }
                    case UNSTABLE_SKIPPED -> {
                        FILES_UNSTABLE_SKIPPED.incrementAndGet();
                        UNSTABLE_FILES.add(p);
                        noteDecision("hot region skipped", "file=" + p.getFileName(), false);
                    }
                    case NO_SIZE_GAIN -> FILES_NO_SIZE_GAIN.incrementAndGet();
                    case LOW_MEMORY_SKIPPED -> {
                        LOW_MEMORY_SKIPS.incrementAndGet();
                        if (GATE.running() > 1) {
                            fullSpeedCeiling = Math.max(1, Math.min(fullSpeedCeiling, GATE.running() - 1));
                            LOW_MEMORY_FILES.add(p);
                        }
                    }
                }
            } catch (InterruptedException e) {
                // awaitHeapHeadroom's Thread.sleep, inside recompressFile, was
                // interrupted (e.g. server shutdown calling shutdownNow() on the
                // executor) - restore the flag and stop, same convention every
                // other interrupt handler in this file already follows.
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                FILES_FAILED.incrementAndGet();
                IntercoolerRuntime.LOGGER.warn("[Intercooler] Recompression failed for {}: {}",
                        p.getFileName(), e.getMessage());
            } catch (OutOfMemoryError e) {
                // Whatever this job held is unreachable again now. Stop the run so the
                // game gets its memory back; the region on disk was never touched.
                FILES_FAILED.incrementAndGet();
                outOfMemoryBackoffUntilMs = System.currentTimeMillis() + OOM_BACKOFF_MS;
                IntercoolerRuntime.LOGGER.error("[Intercooler] Ran out of memory while cold-compressing {} "
                        + "(heap headroom now {} MB). The file was left as it was. Stopping this run; "
                        + "automatic runs pause for 30 minutes.", p.getFileName(),
                        HeapGauge.mb(HeapGauge.headroom()));
                IS_MANUAL.set(false);
                interruptWorker();
            } catch (Throwable t) {
                // Anything else (a native zstd error, a malformed chunk) only costs this one
                // file: log it with the file name and keep going with the next region.
                FILES_FAILED.incrementAndGet();
                IntercoolerRuntime.LOGGER.warn("[Intercooler] Recompression failed for {} and was skipped "
                        + "(the file was left as it was).", p.getFileName(), t);
            } finally {
                BYTES_DONE.addAndGet(fileBytes);
                GATE.release(need);
            }
        });
        return true;
    }

    private static boolean isRegionUnstable(Path path) {
        Path abs = path.toAbsolutePath().normalize();
        for (LinearRegionFile r : LinearRegionFile.ALL_OPEN) {
            if (r.getNormalizedPath().equals(abs)) {
                return r.isDirty() || r.isFlushing();
            }
        }
        return false;
    }

    private static int availableHeapPercent() {
        long max = HeapGauge.maxHeap();
        if (max == Long.MAX_VALUE) return 100;
        return (int) Math.max(0L, Math.min(100L, HeapGauge.headroomAfterGc() * 100L / max));
    }

    /**
     * Light is only stripped by a run somebody started (coldStripLight on). The automatic passes
     * pack what players just visited, and the game has only just recalculated the light there:
     * stripping it again would make every visit recalculate and save the same chunks once more.
     */
    static boolean stripLightNow() {
        return IntercoolerConfig.isColdStripLight() && !(RUNNING.get() && !IS_MANUAL.get());
    }

    /** Tests only: forces a tiny part size so multi-part segments can be exercised with small regions. */
    static volatile long testPartBudgetOverride = 0L;

    /** Raw chunk bytes per cold piece: the config cap, lowered on small heaps (max heap / 48, at least 16 MB). */
    static long coldPartBudgetBytes() {
        if (testPartBudgetOverride > 0L) return testPartBudgetOverride;
        long cfg = IntercoolerConfig.getColdPieceMB() * 1024L * 1024L;
        long heapCap = Math.max(16L * 1024L * 1024L, HeapGauge.maxHeap() / 48L);
        return Math.min(cfg, heapCap);
    }

    /**
     * Rough peak heap of packing a region: the body, a light-stripped copy, and about six
     * times one part (column streams, the joined blob and the compressed output).
     */
    static long coldHeapNeed(long bodyBytes, long partBudget) {
        // The second body-sized copy only exists when light is stripped.
        long bodies = stripLightNow() ? 2L : 1L;
        return bodyBytes * bodies + Math.min(bodyBytes, partBudget) * 6L + 16L * 1024L * 1024L;
    }

    /**
     * Heap kept free for the game while a cold job runs: an eighth of the max heap,
     * at least 512 MB and at most 2 GB. Before 1.0.5 this was a quarter, which on a
     * 10-12 GB heap reserved more than the usual free heap and skipped every region.
     */
    static long coldReserveBytes(long maxHeap) {
        return Math.max(512L * 1024L * 1024L, Math.min(2048L * 1024L * 1024L, maxHeap / 8L));
    }

    /** Heap a cold job may use: free heap (old-gen garbage counted as free) minus the reserve. */
    static long coldUsableHeap() {
        long max = HeapGauge.maxHeap();
        if (max == Long.MAX_VALUE) return Long.MAX_VALUE;
        return HeapGauge.headroomAfterGc() - coldReserveBytes(max);
    }

    /** True if {@code need} more bytes fit in the heap a cold job may use. */
    static boolean hasColdHeadroom(long need) {
        return coldUsableHeap() >= need;
    }

    /** Logs the first low-memory skip of a run; the rest are counted in the run's summary. */
    private static final AtomicBoolean LOW_MEMORY_LOGGED = new AtomicBoolean(false);

    private static void noteLowMemorySkip(Path path, long need) {
        if (LOW_MEMORY_LOGGED.compareAndSet(false, true)) {
            long max = HeapGauge.maxHeap();
            IntercoolerRuntime.LOGGER.info("[Intercooler] Skipping cold compression of {} for now: it needs about {} MB "
                            + "more heap, and only {} MB is usable ({} MB free minus {} MB kept for the game). "
                            + "Other regions that are too big right now are counted in the run summary and tried "
                            + "again on a later run.",
                    path.getFileName(), HeapGauge.mb(need), HeapGauge.mb(Math.max(0L, coldUsableHeap())),
                    HeapGauge.mb(HeapGauge.headroomAfterGc()), HeapGauge.mb(coldReserveBytes(max)));
        }
    }

    private static void awaitHeapHeadroom(Path path) throws InterruptedException {
        int thresholdPercent = IntercoolerConfig.getRecompressMinFreeRamPercent();
        boolean counted = false;
        while (availableHeapPercent() < thresholdPercent) {
            boolean fast = isFullSpeed();
            if (fast && counted) {
                Thread.sleep(LOW_RAM_BACKOFF_FAST_MS);
                continue;
            }
            counted = true;
            LOW_RAM_PAUSES.incrementAndGet();
            noteDecision("low RAM pause",
                    "file=" + path.getFileName() + " free=" + availableHeapPercent() + "%", true);
            IntercoolerRuntime.LOGGER.info(
                    "[Intercooler] Pausing recompression for {} because JVM heap headroom is {}% (< {}%).",
                    path.getFileName(), availableHeapPercent(), thresholdPercent);
            Thread.sleep(fast ? LOW_RAM_BACKOFF_FAST_MS : LOW_RAM_BACKOFF_MS);
        }
    }

    private static void noteDecision(String summary, String detail, boolean infoLevel) {
        long nowMs = System.currentTimeMillis();
        lastDecisionAtMs = nowMs;
        lastDecisionSummary = summary;
        lastDecisionDetail = detail;
        long lastLogMs = LAST_DECISION_LOG_MS.get();
        if (nowMs - lastLogMs < DECISION_LOG_MIN_INTERVAL_MS) {
            return;
        }
        if (!LAST_DECISION_LOG_MS.compareAndSet(lastLogMs, nowMs)) {
            return;
        }
        String message = "[Intercooler] Recompression: " + summary + " (" + detail + ")";
        if (infoLevel) {
            IntercoolerRuntime.LOGGER.info(message);
        } else {
            IntercoolerRuntime.LOGGER.debug(message);
        }
    }

    // -------------------------------------------------------------------------
    // File-level recompression — package-private so backup logic can use it
    // -------------------------------------------------------------------------

    static RecompressResult recompressFile(
            Path path, CompressionAlgorithm.Algorithm targetAlgorithm, int targetLevelOrQuality)
            throws IOException, InterruptedException {
        return recompressFile(path, targetAlgorithm, targetLevelOrQuality, null);
    }

    /** {@code keepHot}: region-local chunks to leave as hot frames (null = pack every chunk). */
    static RecompressResult recompressFile(
            Path path, CompressionAlgorithm.Algorithm targetAlgorithm, int targetLevelOrQuality,
            BitSet keepHot)
            throws IOException, InterruptedException {
        if (isRegionUnstable(path)) {
            return new RecompressResult(RecompressOutcome.UNSTABLE_SKIPPED, 0L);
        }

        // Read only the outer header (32 bytes) to check compression level.
        // Avoids reading the entire file for the common case of already-maxed files.
        byte[] header = new byte[32];
        try (java.io.InputStream in = Files.newInputStream(path)) {
            if (in.read(header) < 32) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
        }
        ByteBuffer hdr = ByteBuffer.wrap(header);
        if (hdr.getLong(0) != LINEAR_SIGNATURE) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }
        if (header[8] != IcRegionCodec.IC_VERSION || !isColdIcFile(path)) {
            // Legacy .linear files and Intercooler hot files always get the cold treatment.
            awaitHeapHeadroom(path);
            return recompressToCold(path, IntercoolerConfig.getColdCompressionLevel(), keepHot);
        }
        CompressionAlgorithm.Encoded current;
        try {
            current = CompressionAlgorithm.decode(header[17] & 0xFF);
        } catch (IllegalArgumentException e) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }

        if (CompressionAlgorithm.isAlreadyAsGoodAs(current, targetAlgorithm, targetLevelOrQuality)
                && !wantsSmallerPieces(path)) {
            return new RecompressResult(RecompressOutcome.ALREADY_OPTIMAL, 0L);
        }

        awaitHeapHeadroom(path);

        // Full recompression needed — now read the whole file.
        return recompressToCold(path, IntercoolerConfig.getColdCompressionLevel(), keepHot);
    }

    static RecompressResult recompressFileTo(
            Path src, Path dst, CompressionAlgorithm.Algorithm targetAlgorithm, int targetLevelOrQuality)
            throws IOException {
        return recompressFileTo(src, dst, targetAlgorithm, targetLevelOrQuality, false);
    }

    /** True if the file is an Intercooler cold file (payload tier byte = cold). */
    static boolean isColdIcFile(Path path) {
        byte[] head = new byte[33];
        try (java.io.InputStream in = Files.newInputStream(path)) {
            if (in.readNBytes(head, 0, 33) < 33) return false;
        } catch (IOException e) {
            return false;
        }
        return head[8] == IcRegionCodec.IC_VERSION && head[32] == IcRegionCodec.TIER_COLD;
    }

    /**
     * In-place cold recompression into the Intercooler cold format. Runs on a
     * low-priority background thread. The swap only happens if no flush
     * replaced the file while we were compressing (see {@link RegionFileGuard}).
     */
    static RecompressResult recompressToCold(Path path, int level) throws IOException {
        return recompressToCold(path, level, null);
    }

    /**
     * Cold recompression that leaves the chunks in {@code keepHot} (region-local
     * indices) as hot frames, so the area around players is not packed only to be
     * rewritten minutes later. Null packs every chunk, like before 1.0.4.
     */
    static RecompressResult recompressToCold(Path path, int level, BitSet keepHot) throws IOException {
        RegionFileGuard.Entry guard = RegionFileGuard.of(path);
        long generationAtRead = guard.generation();
        LinearRegionFile.EncodedLinearFile encoded = LinearRegionFile.readEncodedLinearFile(path);
        if (encoded.headerSignature != LINEAR_SIGNATURE || encoded.footerSignature != LINEAR_SIGNATURE) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }
        int oldLen = encoded.compressedBodyLength;
        boolean alreadyCold = encoded.version == IcRegionCodec.IC_VERSION
                && oldLen > 0 && encoded.compressedBody[0] == IcRegionCodec.TIER_COLD;
        if (!ZstdSupport.isStreamingSupported() && level > ZstdSupport.FALLBACK_ONE_SHOT_MAX_LEVEL) {
            // Without streaming, a level-22 call would hold one long JNI critical section. Skip.
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }
        int levelByte = CompressionAlgorithm.encodeZstd(level) & 0xFF;
        boolean resplit = wantsSmallerPieces(path);
        if (alreadyCold && !resplit && (encoded.compressionLevel & 0xFF) >= levelByte) {
            return new RecompressResult(RecompressOutcome.ALREADY_OPTIMAL, 0L);
        }
        long partBudget = coldPartBudgetBytes();
        // Cheap pre-check before unpacking anything: one part's working set must fit.
        if (!hasColdHeadroom(coldHeapNeed(partBudget, partBudget) - partBudget)) {
            noteLowMemorySkip(path, coldHeapNeed(partBudget, partBudget) - partBudget);
            return new RecompressResult(RecompressOutcome.LOW_MEMORY_SKIPPED, 0L);
        }
        byte[] body;
        try {
            body = LinearRegionFile.decompressEncodedLinearFile(path, encoded).bytes;
        } catch (IOException e) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }
        long newestTimestamp = encoded.newestTimestamp;
        encoded = null; // the compressed copy is no longer needed
        if (isRegionUnstable(path) || guard.generation() != generationAtRead) {
            return new RecompressResult(RecompressOutcome.UNSTABLE_SKIPPED, 0L);
        }
        long need = coldHeapNeed(body.length, partBudget) - body.length; // the body is already allocated
        if (!hasColdHeadroom(need)) {
            noteLowMemorySkip(path, need);
            return new RecompressResult(RecompressOutcome.LOW_MEMORY_SKIPPED, 0L);
        }

        // Which present chunks go cold: all of them, minus the keep-hot area.
        BitSet present = new BitSet(IcRegionCodec.CHUNKS);
        ByteBuffer ph = ByteBuffer.wrap(body, 0, IcRegionCodec.INNER_HEADER_SIZE);
        for (int i = 0; i < IcRegionCodec.CHUNKS; i++) {
            if (ph.getInt() > 0) present.set(i);
            ph.getInt();
        }
        BitSet coldMask = (BitSet) present.clone();
        if (keepHot != null) coldMask.andNot(keepHot);
        if (coldMask.isEmpty()) {
            return new RecompressResult(RecompressOutcome.ALREADY_OPTIMAL, 0L); // all of it is near a player
        }
        boolean partial = coldMask.cardinality() < present.cardinality();
        int hotLevel = Math.max(1, Math.min(21, IntercoolerConfig.getCompressionLevel()));
        if (partial) levelByte = CompressionAlgorithm.encodeZstd(hotLevel) & 0xFF;

        IcRegionCodec.ColdOptions opts = new IcRegionCodec.ColdOptions(level, IntercoolerConfig.getColdWindowLog(),
                partBudget, stripLightNow());
        IcRegionCodec.ColdResult cold = partial
                ? IcRegionCodec.encodeCold(body, opts, coldMask, IcDictionaries.forNewFrames(), hotLevel)
                : IcRegionCodec.encodeCold(body, opts);
        byte[] payload = cold.payload();
        if ((alreadyCold || partial) && !resplit && payload.length >= oldLen) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }

        CRC32 crc32 = new CRC32();
        crc32.update(payload);
        int chunkCount = 0;
        ByteBuffer bh = ByteBuffer.wrap(body, 0, IcRegionCodec.INNER_HEADER_SIZE);
        for (int i = 0; i < IcRegionCodec.CHUNKS; i++) {
            if (bh.getInt() > 0) chunkCount++;
            bh.getInt();
        }
        byte[] out = new byte[32 + payload.length + 8];
        ByteBuffer ob = ByteBuffer.wrap(out);
        ob.putLong(LINEAR_SIGNATURE);
        ob.put(IcRegionCodec.IC_VERSION);
        ob.putLong(newestTimestamp);
        ob.put((byte) levelByte);
        ob.putShort((short) chunkCount);
        ob.putInt(payload.length);
        ob.putLong(crc32.getValue());
        ob.put(payload);
        ob.putLong(LINEAR_SIGNATURE);

        Path wip = path.resolveSibling(path.getFileName() + ".recompress.wip");
        guard.lock.lock();
        try {
            // Re-check under the lock that serializes every file replacement:
            // if any save landed since we read the file, our copy is stale.
            if (guard.generation() != generationAtRead || isRegionUnstable(path)) {
                return new RecompressResult(RecompressOutcome.UNSTABLE_SKIPPED, 0L);
            }
            AtomicFiles.replace(wip, path, out, 0, out.length);
            guard.bump();
            // A clean cached copy of this region still has the old hot layout; drop it so
            // the next access loads the cold file instead of flushing it hot again.
            LinearRegionFile.forgetCachedCopyAfterRewrite(path.toAbsolutePath().normalize());
        } finally {
            guard.lock.unlock();
            Files.deleteIfExists(wip);
        }
        CHUNKS_PACKED.addAndGet(coldMask.cardinality());
        CHUNKS_KEPT_HOT.addAndGet(present.cardinality() - coldMask.cardinality());
        IntercoolerStats.recordColdRecompress(cold.encodeNs(), body.length, payload.length, cold.usedColumns());
        return new RecompressResult(RecompressOutcome.UPGRADED, oldLen - (long) payload.length);
    }

    static RecompressResult recompressFileTo(
            Path src, Path dst, CompressionAlgorithm.Algorithm targetAlgorithm, int targetLevelOrQuality,
            boolean reuseBuffers)
            throws IOException {
        if (src.toAbsolutePath().normalize().equals(dst.toAbsolutePath().normalize())) {
            return recompressToCold(src, IntercoolerConfig.getColdCompressionLevel());
        }
        reuseBuffers = reuseBuffers && !SMALL_HEAP;
        if (targetAlgorithm == CompressionAlgorithm.Algorithm.ZSTD
                && !ZstdSupport.isStreamingSupported()
                && targetLevelOrQuality > ZstdSupport.FALLBACK_ONE_SHOT_MAX_LEVEL) {
            // Streaming is unavailable on this system, so a high-level compress would be one long native call
            // that blocks garbage collection (the freeze this code exists to avoid). In-place idle recompression
            // isn't worth that; backups use a fast level instead (and are labeled with that level honestly).
            if (src.equals(dst)) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
            targetLevelOrQuality = ZstdSupport.FALLBACK_ONE_SHOT_MAX_LEVEL;
        }
        LinearRegionFile.EncodedLinearFile encoded = LinearRegionFile.readEncodedLinearFile(src);
        if (encoded.headerSignature != LINEAR_SIGNATURE) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }
        if (encoded.footerSignature != LINEAR_SIGNATURE) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }

        byte  version    = 1; // copies (backups) are always classic .linear v1 bodies
        long  newestTs   = encoded.newestTimestamp;
        short chunkCount = encoded.chunkCount;

        CompressionAlgorithm.Encoded current;
        try {
            current = CompressionAlgorithm.decode(encoded.compressionLevel & 0xFF);
        } catch (IllegalArgumentException e) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }

        if (src.equals(dst) && CompressionAlgorithm.isAlreadyAsGoodAs(current, targetAlgorithm, targetLevelOrQuality)) {
            return new RecompressResult(RecompressOutcome.ALREADY_OPTIMAL, 0L);
        }

        int compBodyLen = encoded.compressedBodyLength;
        if (compBodyLen <= 0) return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);

        // Decompress whatever algorithm this file is CURRENTLY stored as -
        // shares the exact same logic LinearRegionFile's own read path uses,
        // so the two never drift out of sync with each other.
        byte[] body;
        int bodyLen;
        if (reuseBuffers
                && encoded.version != IcRegionCodec.IC_VERSION
                && targetAlgorithm == CompressionAlgorithm.Algorithm.ZSTD
                && current.algorithm() == CompressionAlgorithm.Algorithm.ZSTD) {
            // Common backup case (live Zstd file -> Zstd backup): decompress straight into the
            // per-thread reusable buffer instead of allocating a fresh array every time. Same Zstd
            // decode steps as LinearRegionFile.decompressEncodedLinearFile. The array may be larger
            // than the body, so bodyLen (not body.length) is the real size from here on.
            long expected = ZstdSupport.decompressedSize(encoded.compressedBody, 0, encoded.compressedBodyLength);
            if (expected <= 0 || expected > Integer.MAX_VALUE) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
            bodyLen = (int) expected;
            byte[][] pool = TL_RECOMPRESS_BUFS.get();
            if (pool[0] == null || pool[0].length < bodyLen) {
                pool[0] = new byte[bodyLen];
            }
            body = pool[0];
            long decoded = ZstdSupport.decompress(body, 0, bodyLen,
                    encoded.compressedBody, 0, encoded.compressedBodyLength);
            if (ZstdSupport.isError(decoded) || decoded != expected) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
        } else {
            try {
                body = LinearRegionFile.decompressEncodedLinearFile(src, encoded).bytes;
            } catch (IOException e) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
            bodyLen = body.length;
        }

        // Recompress at the target algorithm/level.
        byte[] out;
        int newLen;
        if (targetAlgorithm == CompressionAlgorithm.Algorithm.BROTLI) {
            byte[] compressed;
            try {
                compressed = BrotliSupport.compress(body, targetLevelOrQuality, 24);
            } catch (RuntimeException e) {
                IntercoolerRuntime.LOGGER.warn("[Intercooler] Brotli compression failed for {}: {}",
                        src.getFileName(), e.getMessage(), e);
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
            newLen = compressed.length;
            if (src.equals(dst) && newLen >= compBodyLen) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
            out = new byte[32 + newLen + 8];
            System.arraycopy(compressed, 0, out, 32, newLen);
        } else {
            int maxCompLen = (int) ZstdSupport.compressBound(bodyLen);
            int outCapacity = 32 + maxCompLen + 8;
            byte[] outBuf;
            if (reuseBuffers) {
                byte[][] outPool = TL_RECOMPRESS_BUFS.get();
                if (outPool[1] == null || outPool[1].length < outCapacity) {
                    outPool[1] = new byte[outCapacity];
                }
                outBuf = outPool[1];
            } else {
                outBuf = new byte[outCapacity];
            }
            // Fresh context with a capped window, freed right after: a thread-local level-22
            // context would keep about 1 GB of native memory on the backup thread for good.
            long written = ZstdSupport.compressStreamBounded(outBuf, 32, maxCompLen, body, 0, bodyLen,
                    targetLevelOrQuality, IntercoolerConfig.getColdWindowLog(), ULTRA_COMPRESS_SLICE_BYTES);
            if (ZstdSupport.isError(written)) return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            newLen = (int) written;
            if (src.equals(dst) && newLen >= compBodyLen) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
            out = outBuf;
        }

        CRC32 crc32 = TL_CRC32.get();
        crc32.reset();
        crc32.update(out, 32, newLen);

        // Lower 32 bits = real CRC32, as always. For Brotli only, upper 32 bits
        // store the decompressed body length, since (unlike Zstd) Brotli has no
        // equivalent embedded content-size the read path can recover on its own.
        long checksumField = crc32.getValue() & 0xFFFFFFFFL;
        if (targetAlgorithm == CompressionAlgorithm.Algorithm.BROTLI) {
            checksumField |= ((long) body.length) << 32;
        }

        byte algorithmByte = targetAlgorithm == CompressionAlgorithm.Algorithm.BROTLI
                ? CompressionAlgorithm.encodeBrotli(targetLevelOrQuality)
                : CompressionAlgorithm.encodeZstd(targetLevelOrQuality);

        ByteBuffer outBuf = ByteBuffer.wrap(out);
        outBuf.putLong(LINEAR_SIGNATURE);
        outBuf.put(version);
        outBuf.putLong(newestTs);
        outBuf.put(algorithmByte);
        outBuf.putShort(chunkCount);
        outBuf.putInt(newLen);
        outBuf.putLong(checksumField);
        outBuf.position(32 + newLen);
        outBuf.putLong(LINEAR_SIGNATURE);

        // Only abort in-place recompression if the region is currently unstable.
        // Backup creation (src != dst) is always safe to proceed.
        if (src.toAbsolutePath().normalize().equals(dst.toAbsolutePath().normalize()) && isRegionUnstable(src)) {
            return new RecompressResult(RecompressOutcome.UNSTABLE_SKIPPED, 0L);
        }

        Path dstParent = dst.getParent();
        if (dstParent != null) {
            Files.createDirectories(dstParent);
        }

        // Atomic rename. Use .recompress.wip so startup recovery ignores/deletes it
        // rather than treating it as a live .linear.wip to promote.
        Path wip = dst.resolveSibling(dst.getFileName() + ".recompress.wip");
        AtomicFiles.replace(wip, dst, out, 0, 32 + newLen + 8);

        return new RecompressResult(RecompressOutcome.UPGRADED, compBodyLen - (long) newLen);
    }

    private static CompressionAlgorithm.Algorithm algorithmFromConfigValue(String configValue) {
        return IntercoolerConfig.BROTLI.equalsIgnoreCase(configValue)
                ? CompressionAlgorithm.Algorithm.BROTLI
                : CompressionAlgorithm.Algorithm.ZSTD;
    }
}
