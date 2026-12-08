package com.ryanmichalak.intercooler;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Heap readings that are not fooled by garbage.
 *
 * <p>{@code Runtime.totalMemory() - freeMemory()} counts everything in the young
 * generation, most of which is garbage that the next young collection frees in a few
 * milliseconds. With G1 that number swings by gigabytes between collections, so code that
 * reacted to it kept "emergency" flushing the same regions every second or two on a
 * healthy 12 GB heap. This gauge counts only the spaces that survive a young collection
 * (old generation, including humongous arrays, and survivors), which is what can actually
 * run the game out of memory.
 */
public final class HeapGauge {

    private HeapGauge() {}

    private static final List<MemoryPoolMXBean> RETAINED_POOLS = new ArrayList<>();
    private static final boolean POOLS_OK;
    /**
     * True for ZGC and Shenandoah. Their heaps grow lazily and hold garbage until the
     * next concurrent cycle, so live usage only reads like a real number right after a
     * collection: use each pool's post-collection usage instead of its current usage.
     */
    private static final boolean CONCURRENT_COLLECTOR;

    static {
        boolean ok = false;
        boolean concurrent = false;
        try {
            for (java.lang.management.GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                String n = gc.getName().toLowerCase(Locale.ROOT);
                if (n.contains("zgc") || n.contains("shenandoah")) concurrent = true;
            }
            boolean sawYoung = false;
            for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                if (pool.getType() != MemoryType.HEAP || !pool.isValid()) continue;
                String name = pool.getName().toLowerCase(Locale.ROOT);
                // G1/Parallel/Serial "Eden", generational ZGC "ZGC Young Generation".
                if (name.contains("eden") || name.contains("young")) { sawYoung = true; continue; }
                RETAINED_POOLS.add(pool);
            }
            // Trust the split for generational collectors (a young space exists), and for
            // single-generation ZGC/Shenandoah, which report post-collection usage.
            ok = !RETAINED_POOLS.isEmpty() && (sawYoung || concurrent);
        } catch (Throwable ignored) {
            RETAINED_POOLS.clear();
        }
        POOLS_OK = ok;
        CONCURRENT_COLLECTOR = concurrent;
    }

    public static boolean isConcurrentCollector() { return CONCURRENT_COLLECTOR; }

    public static long maxHeap() {
        long max = Runtime.getRuntime().maxMemory();
        return max <= 0L ? Long.MAX_VALUE : max;
    }

    /** Raw used heap, including young garbage. */
    public static long usedRaw() {
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    /** Heap that survives a young collection: old generation plus survivors. */
    public static long retained() {
        if (!POOLS_OK) return usedRaw();
        long sum = 0L;
        try {
            for (MemoryPoolMXBean pool : RETAINED_POOLS) {
                MemoryUsage u = pool.getUsage();
                if (u == null) continue;
                long used = u.getUsed();
                if (CONCURRENT_COLLECTOR) {
                    // Live data as of the last cycle; current usage is mostly not-yet-collected garbage.
                    MemoryUsage after = pool.getCollectionUsage();
                    if (after != null && after.getUsed() > 0L) used = Math.min(used, after.getUsed());
                }
                sum += used;
            }
        } catch (Throwable t) {
            return usedRaw();
        }
        return Math.min(sum, usedRaw());
    }

    /** Free heap that is really free, i.e. max heap minus retained data. */
    public static long headroom() {
        long max = maxHeap();
        if (max == Long.MAX_VALUE) return Long.MAX_VALUE;
        return Math.max(0L, max - retained());
    }

    /**
     * Heap that is free or holds only garbage, as of the last collection that cleaned
     * the old generation (1.0.5). G1 leaves dead objects in the old generation until its
     * next mixed or full cycle, so on a busy Terrain Diffusion server "retained" can read
     * 8 GB while only 3.5 GB is live, and any allocation that needs that room simply
     * triggers the collection that frees it. Never lower than {@link #headroom()}.
     */
    public static long headroomAfterGc() {
        long max = maxHeap();
        if (max == Long.MAX_VALUE) return Long.MAX_VALUE;
        long now = headroom();
        if (!POOLS_OK) return now;
        long live = 0L;
        try {
            for (MemoryPoolMXBean pool : RETAINED_POOLS) {
                MemoryUsage u = pool.getUsage();
                if (u == null) continue;
                long used = u.getUsed();
                MemoryUsage after = pool.getCollectionUsage();
                if (after != null && after.getUsed() > 0L) used = Math.min(used, after.getUsed());
                live += used;
            }
        } catch (Throwable t) {
            return now;
        }
        return Math.max(now, max - live);
    }

    public static int headroomPercent() {
        long max = maxHeap();
        if (max == Long.MAX_VALUE) return 100;
        return (int) Math.max(0L, Math.min(100L, headroom() * 100L / max));
    }

    public static long mb(long bytes) {
        return bytes / (1024L * 1024L);
    }
}
