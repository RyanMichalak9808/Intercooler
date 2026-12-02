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

    static {
        boolean ok = false;
        try {
            boolean sawEden = false;
            for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                if (pool.getType() != MemoryType.HEAP || !pool.isValid()) continue;
                String name = pool.getName().toLowerCase(Locale.ROOT);
                if (name.contains("eden")) { sawEden = true; continue; }
                RETAINED_POOLS.add(pool);
            }
            // Only trust the split for generational collectors that report an eden space.
            ok = sawEden && !RETAINED_POOLS.isEmpty();
        } catch (Throwable ignored) {
            RETAINED_POOLS.clear();
        }
        POOLS_OK = ok;
    }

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
                if (u != null) sum += u.getUsed();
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

    public static int headroomPercent() {
        long max = maxHeap();
        if (max == Long.MAX_VALUE) return 100;
        return (int) Math.max(0L, Math.min(100L, headroom() * 100L / max));
    }

    public static long mb(long bytes) {
        return bytes / (1024L * 1024L);
    }
}
