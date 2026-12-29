package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.HeapGauge;
import com.ryanmichalak.intercooler.IntercoolerRuntime;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Turns unpacked chunks of open regions back into small frames on a few background threads.
 *
 * <p>Reading or saving a chunk leaves its unpacked bytes behind. Packing them takes longer
 * than the game should wait, so it happens here. The amount of unpacked data waiting is
 * limited by heap size: past the limit the thread that produces more packs it itself.
 */
final class RegionPacker {

    private RegionPacker() {}

    private static final long LIMIT = limitFor(HeapGauge.maxHeap());
    private static final AtomicLong WAITING_BYTES = new AtomicLong();
    private static final Set<LinearRegionFile> QUEUED = ConcurrentHashMap.newKeySet();
    private static final ThreadPoolExecutor POOL = createPool();

    private static ThreadPoolExecutor createPool() {
        int threads = Math.max(1, Math.min(3, Runtime.getRuntime().availableProcessors() / 4));
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "intercooler-packer");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** A 24th of the heap, at least 64 MB and at most 384 MB. */
    static long limitFor(long maxHeap) {
        return Math.max(64L << 20, Math.min(384L << 20, maxHeap / 24L));
    }

    static void addWaiting(long bytes) {
        if (bytes != 0L) WAITING_BYTES.addAndGet(bytes);
    }

    static long waitingBytes() {
        return WAITING_BYTES.get();
    }

    static void submit(LinearRegionFile region) {
        if (WAITING_BYTES.get() > LIMIT) {
            pack(region);
            return;
        }
        if (!QUEUED.add(region)) return;
        POOL.execute(() -> {
            QUEUED.remove(region); // first, so bytes added from here on queue the region again
            pack(region);
        });
    }

    /** Runs {@code task} soon if {@code bytes} more unpacked data are welcome, otherwise not at all. */
    static void prefetch(long bytes, Runnable task) {
        if (WAITING_BYTES.get() + bytes > LIMIT) return;
        if (HeapGauge.headroomAfterGc() < 4L * LIMIT) return;
        POOL.execute(task);
    }

    private static void pack(LinearRegionFile region) {
        try {
            region.packWaiting();
        } catch (Exception e) {
            // Nothing is lost: the unpacked bytes stay and the next save packs them.
            IntercoolerRuntime.LOGGER.warn("[Intercooler] Could not pack {} in memory: {}", region, e.toString());
        }
    }
}
