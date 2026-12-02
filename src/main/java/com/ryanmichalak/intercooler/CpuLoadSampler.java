package com.ryanmichalak.intercooler;

import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.util.Locale;

/**
 * JVM process and whole-system CPU load for diagnostics.
 *
 * <p>{@code com.sun.management.OperatingSystemMXBean.getCpuLoad()} and
 * {@code getProcessCpuLoad()} return a negative value on their first call, and
 * on Windows they read Performance Data Helper (PDH) counters, which are
 * missing or corrupt on many installs (the log then also shows OSHI warnings
 * such as "Failed to locate performance object for Process in the
 * registry"). Process load therefore falls back to the delta of
 * {@code getProcessCpuTime()} (GetProcessTimes on Windows, which always
 * works) between two samples, divided by wall time and core count.
 *
 * <p>{@link #tick()} is called once a second from the server tick, so every
 * reading covers about the last second and one exists before the first slow
 * save asks for it. On Windows with broken PDH counters the system figure
 * stays {@code n/a}; {@code lodctr /R} in an admin prompt rebuilds them.
 */
public final class CpuLoadSampler {

    private CpuLoadSampler() {}

    /** Loads as fractions 0..1; a negative value means unavailable. */
    public record CpuLoad(double process, double system, String processSource) {
        public boolean hasProcess() { return process >= 0.0; }
        public boolean hasSystem()  { return system >= 0.0; }

        /** For log lines: {@code 63% process / 88% system}. */
        public String describe() {
            return pct(process) + " process / " + pct(system) + " system";
        }

        public static String pct(double v) {
            return v < 0.0 ? "n/a" : String.format(Locale.ROOT, "%.0f%%", v * 100.0);
        }
    }

    /** Minimum wall time between two samples used for the CPU-time delta. */
    static final long MIN_WINDOW_NS = 250_000_000L;

    private static long lastCpuNs = -1L;
    private static long lastWallNs;
    private static double lastDeltaLoad = -1.0;
    private static double lastSystemLoad = -1.0;
    private static long lastTickNs = Long.MIN_VALUE;

    /**
     * Takes a sample: process load from the CPU-time delta since the previous
     * tick, system load from the OS bean (which also measures since its
     * previous call, so calling it here once a second gives a one second
     * window instead of the near-zero window a log line would see).
     */
    public static synchronized void tick() {
        long now = System.nanoTime();
        sampleDelta(now);
        try {
            OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
            if (bean instanceof com.sun.management.OperatingSystemMXBean sun) {
                double s = sun.getCpuLoad();
                lastSystemLoad = (s >= 0.0 && !Double.isNaN(s)) ? s : -1.0;
            }
        } catch (Throwable ignored) {
            lastSystemLoad = -1.0;
        }
        lastTickNs = now;
    }

    /** Current reading from the last tick (taking one first if none is recent). Never throws. */
    public static synchronized CpuLoad sample() {
        long now = System.nanoTime();
        if (lastTickNs == Long.MIN_VALUE || now - lastTickNs > 5_000_000_000L) tick();
        double process = lastDeltaLoad;
        String source = "cpu-time";
        if (process < 0.0) {
            // No two CPU-time samples yet: ask the OS bean as a last resort.
            source = "n/a";
            try {
                OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
                if (bean instanceof com.sun.management.OperatingSystemMXBean sun) {
                    double p = sun.getProcessCpuLoad();
                    if (p > 0.0 && !Double.isNaN(p)) {
                        process = p;
                        source = "os";
                    }
                }
            } catch (Throwable ignored) {
                // diagnostics only
            }
        }
        double system = lastSystemLoad;
        // A system load below the process load is a stale or broken counter.
        if (system >= 0.0 && process >= 0.0 && system + 0.02 < process) system = -1.0;
        return new CpuLoad(process, system, source);
    }

    /** Returns the latest CPU-time based process load, or -1 before two samples exist. */
    private static double sampleDelta(long nowNs) {
        long cpuNs = processCpuTimeNs();
        if (cpuNs < 0L) return -1.0;
        if (lastCpuNs < 0L) {
            lastCpuNs = cpuNs;
            lastWallNs = nowNs;
            return lastDeltaLoad;
        }
        long wall = nowNs - lastWallNs;
        if (wall >= MIN_WINDOW_NS) {
            lastDeltaLoad = loadFromDelta(cpuNs - lastCpuNs, wall, Runtime.getRuntime().availableProcessors());
            lastCpuNs = cpuNs;
            lastWallNs = nowNs;
        }
        return lastDeltaLoad;
    }

    static double loadFromDelta(long cpuDeltaNs, long wallDeltaNs, int cores) {
        if (wallDeltaNs <= 0L || cores <= 0 || cpuDeltaNs < 0L) return -1.0;
        double load = (double) cpuDeltaNs / ((double) wallDeltaNs * cores);
        return Math.max(0.0, Math.min(1.0, load));
    }

    private static long processCpuTimeNs() {
        try {
            OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
            if (bean instanceof com.sun.management.OperatingSystemMXBean sun) {
                return sun.getProcessCpuTime();
            }
        } catch (Throwable ignored) {
            // fall through
        }
        return -1L;
    }

    static synchronized void resetForTest() {
        lastCpuNs = -1L;
        lastWallNs = 0L;
        lastDeltaLoad = -1.0;
        lastSystemLoad = -1.0;
        lastTickNs = Long.MIN_VALUE;
    }
}
