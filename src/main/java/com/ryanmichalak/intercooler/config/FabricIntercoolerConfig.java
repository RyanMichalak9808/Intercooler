package com.ryanmichalak.intercooler.config;

/**
 * Fabric-side config model stored at config/intercooler-server.toml.
 * Legacy config/intercooler-server.json is migrated forward automatically.
 * Field names and defaults intentionally match ForgeIntercoolerConfig for easy comparison.
 *
 * Config changes require a server restart to take effect; hot-reload is not
 * implemented because it is never critical on a headless server.
 */
public class FabricIntercoolerConfig {

    /** Zstd level for hot writes. Only changed chunks are compressed, each as its own frame. */
    public int compressionLevel = 7;

    /** Use the built-in TTD-trained zstd dictionary for hot chunk frames. */
    public boolean hotDictionary = true;

    /** Zstd level for cold (idle) recompression of a whole region. */
    public int coldCompressionLevel = 19;

    /**
     * Cap on the zstd match window for cold compression, as a power of two (23 = 8 MB).
     * Bounds native (off-heap) memory: level 22 with zstd's own window used about 1 GB per
     * worker. 0 lets zstd choose.
     */
    public int coldWindowLog = 23;

    /**
     * Largest amount of chunk data (MB) packed into one cold part. Tall regions are split
     * into several parts so packing and unpacking never needs gigabytes of heap.
     */
    public int coldSegmentMaxMB = 64;

    /**
     * Drop stored sky/block light from cold regions. Minecraft relights those
     * chunks on its light thread when they load again. Smaller worlds, slower
     * first load of a cold chunk.
     */
    public boolean coldStripLight = false;

    /** Low-priority threads for cold recompression (1 or 2). */
    public int coldThreads = 1;

    /**
     * Threads for a cold run started by a command while nobody is online (0 to 32).
     * 0 = all CPU cores but one.
     */
    public int coldFullSpeedThreads = 0;

    /**
     * Pack quiet regions into the cold tier in the background while players are
     * online, instead of only after the whole server has been idle. Chunks near a
     * player are left hot.
     */
    public boolean coldWhilePlaying = true;

    /** Chunks within this many chunks of a player stay hot during cold packing. */
    public int coldKeepHotRadius = 20;

    /** While players are online, only regions unwritten for this many minutes are packed. */
    public int coldRegionQuietMinutes = 10;

    /** Region files kept open in the cache. Higher is faster, lower uses less RAM. */
    public int regionCacheSize = 128;

    /** Keep a .linear.bak in a backups/ folder next to each region file. */
    public boolean backupEnabled = true;

    /** Minimum unique chunk changes since the last completed backup before a refresh is allowed. */
    public int backupMinChangedChunks = 32;

    /** Minimum changed payload volume since the last completed backup before a refresh is allowed. */
    public int backupMinChangedKb = 2048;

    /** Maximum age of a changed backup before it must be refreshed. */
    public int backupMaxAgeMinutes = 30;

    /** Region quiet time required before a backup refresh is allowed. */
    public int backupQuietSeconds = 60;

    /** Dirty regions submitted to the flush executor per server tick during world saves. */
    public int regionsPerSaveTick = 4;

    /** Confirmation window shared by prune-chunks and sync-backups. */
    public int confirmWindowSeconds = 60;

    /** Lower bound for the dynamic pressure-flush dirty-region target. */
    public int pressureFlushMinDirtyRegions = 4;

    /** Upper bound for the dynamic pressure-flush dirty-region target. */
    public int pressureFlushMaxDirtyRegions = 16;

    /** Warn if a region read or write takes longer than this many milliseconds. -1 disables it. */
    public int slowIoThresholdMs = 500;

    /** Warn before writing when free disk space drops below this many GB. -1 disables it. */
    public int diskSpaceWarnGb = 1;

    /** Enable automatic idle recompression after the server has been quiet for a while. */
    public boolean autoRecompressEnabled = true;

    /** Minutes with no chunk I/O before automatic recompression may start. */
    public int idleThresholdMinutes = 20;

    /** Minimum available JVM heap headroom required before recompression continues. */
    public int recompressMinFreeRamPercent = 15;

    /** Maximum cumulative InhabitedTime (ticks) a chunk can have and still be prune-eligible. */
    public int pruneMaxInhabitedTimeTicks = 1200;

    /** Hours a region file must be untouched before its chunks are prune-eligible. */
    public int pruneMinRegionQuietHours = 12;

    /** Which algorithm the idle/AFK recompressor uses for cold storage: "zstd" or "brotli". */
    public String idleRecompressAlgorithm = "zstd";

    /** Which algorithm backups use for cold storage: "zstd" or "brotli". */
    public String backupCompressionAlgorithm = "zstd";

    /** If true, a backup is queued right after each .mca -> .linear conversion. */
    public boolean backupOnConvert = true;

    /**
     * If true, converts every legacy .mca file in the world to .linear immediately
     * on startup, before the world becomes joinable. If false, conversion still
     * happens automatically for the whole world, but runs in the background after
     * the server has finished starting.
     */
    public boolean bulkConvertOnLoad = false;

    public void validate() {
        compressionLevel     = clamp(compressionLevel,     1,  22);
        coldCompressionLevel = clamp(coldCompressionLevel, 1,  22);
        coldThreads          = clamp(coldThreads,          1,  2);
        coldFullSpeedThreads = clamp(coldFullSpeedThreads, 0, 32);
        coldWindowLog        = coldWindowLog == 0 ? 0 : clamp(coldWindowLog, 20, 27);
        coldSegmentMaxMB     = clamp(coldSegmentMaxMB,     8,  512);
        coldKeepHotRadius    = clamp(coldKeepHotRadius,    0,  256);
        coldRegionQuietMinutes = clamp(coldRegionQuietMinutes, 0, 1440);
        regionCacheSize      = clamp(regionCacheSize,      8,  1024);
        backupMinChangedChunks = clamp(backupMinChangedChunks, 1, 1024);
        backupMinChangedKb = clamp(backupMinChangedKb, 64, 262144);
        backupMaxAgeMinutes = clamp(backupMaxAgeMinutes, 1, 10080);
        backupQuietSeconds = clamp(backupQuietSeconds, 0, 3600);
        regionsPerSaveTick   = clamp(regionsPerSaveTick,   1,  64);
        confirmWindowSeconds = clamp(confirmWindowSeconds, 10, 3600);
        pressureFlushMinDirtyRegions = clamp(pressureFlushMinDirtyRegions, 1, 64);
        pressureFlushMaxDirtyRegions = clamp(pressureFlushMaxDirtyRegions, 1, 128);
        pressureFlushMaxDirtyRegions = Math.max(pressureFlushMinDirtyRegions, pressureFlushMaxDirtyRegions);
        slowIoThresholdMs    = Math.max(-1, slowIoThresholdMs);
        diskSpaceWarnGb      = Math.max(-1, diskSpaceWarnGb);
        idleThresholdMinutes = clamp(idleThresholdMinutes, 5, 1440);
        recompressMinFreeRamPercent = clamp(recompressMinFreeRamPercent, 5, 50);
        pruneMaxInhabitedTimeTicks = clamp(pruneMaxInhabitedTimeTicks, 0, 1_000_000);
        pruneMinRegionQuietHours   = clamp(pruneMinRegionQuietHours, 0, 8760); // 0 = disabled, up to a year
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
