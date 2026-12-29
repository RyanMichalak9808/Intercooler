package com.ryanmichalak.intercooler.config;

/**
 * Loader-agnostic config values for Intercooler.
 *
 * All mod logic reads from this class. Loader-specific implementations
 * (ForgeIntercoolerConfig, FabricIntercoolerConfig) push values in via update()
 * on load and whenever the config changes.
 *
 * Volatile fields ensure cross-thread visibility without locking —
 * config reads happen on chunk I/O threads constantly.
 */
public final class IntercoolerConfig {

    private IntercoolerConfig() {}

    /** Valid values for backupCompressionAlgorithm / idleRecompressAlgorithm. */
    public static final String ZSTD = "zstd";
    public static final String BROTLI = "brotli";

    // -------------------------------------------------------------------------
    // Live values — read by all mod code
    // -------------------------------------------------------------------------

    private static volatile int     compressionLevel     = 7;
    private static volatile int     regionCacheSize      = 256;
    private static volatile boolean backupEnabled        = true;
    private static volatile int     backupMinChangedChunks = 32;
    private static volatile int     backupMinChangedKb = 2048;
    private static volatile int     backupMaxAgeMinutes = 30;
    private static volatile int     backupQuietSeconds = 60;
    private static volatile int     regionsPerSaveTick   = 4;
    private static volatile int     confirmWindowSeconds = 60;
    private static volatile int     pressureFlushMinDirtyRegions = 4;
    private static volatile int     pressureFlushMaxDirtyRegions = 16;
    private static volatile int     slowIoThresholdMs    = 500;
    private static volatile int     diskSpaceWarnGb      = 1;
    private static volatile boolean autoRecompressEnabled = true;
    private static volatile int     idleThresholdMinutes  = 20;
    private static volatile int     recompressMinFreeRamPercent = 15;
    private static volatile boolean bulkConvertOnLoad = true;
    private static volatile int     pruneMaxInhabitedTimeTicks = 1200;
    private static volatile int     pruneMinRegionQuietHours = 12;
    private static volatile String  backupCompressionAlgorithm = ZSTD;
    private static volatile String  idleRecompressAlgorithm    = ZSTD;
    private static volatile boolean backupOnConvert = true;
    private static volatile boolean hotDictionaryEnabled = true;
    private static volatile int     coldCompressionLevel = 19;
    private static volatile int     coldWindowLog = 23;
    private static volatile int     coldSegmentMaxMB = 64;
    private static volatile boolean coldStripLight = false;
    private static volatile int     coldThreads = 1;
    private static volatile int     coldFullSpeedThreads = 0;
    private static volatile boolean coldWhilePlaying = true;
    private static volatile int     coldKeepHotRadius = 20;
    private static volatile int     coldRegionQuietMinutes = 10;

    // -------------------------------------------------------------------------
    // Getters — called everywhere in mod logic
    // -------------------------------------------------------------------------

    public static int     getCompressionLevel()     { return compressionLevel; }
    public static int     getRegionCacheSize()      { return regionCacheSize; }
    public static boolean isBackupEnabled()         { return backupEnabled; }
    public static int     getBackupMinChangedChunks() { return backupMinChangedChunks; }
    public static long    getBackupMinChangedBytes()  { return backupMinChangedKb * 1024L; }
    public static int     getBackupMaxAgeMinutes()    { return backupMaxAgeMinutes; }
    public static int     getBackupQuietSeconds()     { return backupQuietSeconds; }
    public static int     getRegionsPerSaveTick()   { return regionsPerSaveTick; }
    public static int     getConfirmWindowSeconds() { return confirmWindowSeconds; }
    public static long    getConfirmWindowMs()      { return confirmWindowSeconds * 1000L; }
    public static int     getPressureFlushMinDirtyRegions() { return pressureFlushMinDirtyRegions; }
    public static int     getPressureFlushMaxDirtyRegions() { return pressureFlushMaxDirtyRegions; }
    public static int     getSlowIoThresholdMs()    { return slowIoThresholdMs; }
    public static int     getDiskSpaceWarnGb()      { return diskSpaceWarnGb; }
    public static boolean isAutoRecompressEnabled() { return autoRecompressEnabled; }
    public static int     getIdleThresholdMinutes() { return idleThresholdMinutes; }
    public static int     getRecompressMinFreeRamPercent() { return recompressMinFreeRamPercent; }
    public static boolean isBulkConvertOnLoad()     { return bulkConvertOnLoad; }
    public static int getPruneMaxInhabitedTimeTicks() { return pruneMaxInhabitedTimeTicks; }
    public static int getPruneMinRegionQuietHours()   { return pruneMinRegionQuietHours; }
    public static long getPruneMinRegionQuietMs()     { return pruneMinRegionQuietHours * 3_600_000L; }
    public static String  getBackupCompressionAlgorithm() { return backupCompressionAlgorithm; }
    public static String  getIdleRecompressAlgorithm()    { return idleRecompressAlgorithm; }
    public static boolean isBackupOnConvert()             { return backupOnConvert; }
    public static boolean isHotDictionaryEnabled()        { return hotDictionaryEnabled; }
    public static int     getColdCompressionLevel()       { return coldCompressionLevel; }
    public static boolean isColdStripLight()              { return coldStripLight; }
    public static int     getColdThreads()                { return coldThreads; }
    /** Threads for a run started by hand with nobody online; 0 = all CPU cores but one. */
    public static int     getColdFullSpeedThreads()       { return coldFullSpeedThreads; }
    public static void    setColdFullSpeedThreads(int n)  { coldFullSpeedThreads = Math.max(0, Math.min(32, n)); }
    public static int     getColdWindowLog()              { return coldWindowLog; }
    public static int     getColdSegmentMaxMB()           { return coldSegmentMaxMB; }
    public static boolean isColdWhilePlaying()            { return coldWhilePlaying; }
    public static int     getColdKeepHotRadius()          { return coldKeepHotRadius; }
    public static int     getColdRegionQuietMinutes()     { return coldRegionQuietMinutes; }


    // -------------------------------------------------------------------------
    // Called by loader-specific config to push current values in
    // -------------------------------------------------------------------------

    public static void update(
            int     compressionLevel,
            int     regionCacheSize,
            boolean backupEnabled,
            int     backupMinChangedChunks,
            int     backupMinChangedKb,
            int     backupMaxAgeMinutes,
            int     backupQuietSeconds,
            int     regionsPerSaveTick,
            int     confirmWindowSeconds,
            int     pressureFlushMinDirtyRegions,
            int     pressureFlushMaxDirtyRegions,
            int     slowIoThresholdMs,
            int     diskSpaceWarnGb,
            boolean autoRecompressEnabled,
            int     idleThresholdMinutes,
            int     recompressMinFreeRamPercent,
            boolean bulkConvertOnLoad,
            int     pruneMaxInhabitedTimeTicks,
            int     pruneMinRegionQuietHours,
            String  idleRecompressAlgorithm,
            String  backupCompressionAlgorithm) {

        IntercoolerConfig.compressionLevel     = compressionLevel;
        IntercoolerConfig.regionCacheSize      = regionCacheSize;
        IntercoolerConfig.backupEnabled        = backupEnabled;
        IntercoolerConfig.backupMinChangedChunks = backupMinChangedChunks;
        IntercoolerConfig.backupMinChangedKb = backupMinChangedKb;
        IntercoolerConfig.backupMaxAgeMinutes = backupMaxAgeMinutes;
        IntercoolerConfig.backupQuietSeconds = backupQuietSeconds;
        IntercoolerConfig.regionsPerSaveTick   = regionsPerSaveTick;
        IntercoolerConfig.confirmWindowSeconds = confirmWindowSeconds;
        IntercoolerConfig.pressureFlushMinDirtyRegions = pressureFlushMinDirtyRegions;
        IntercoolerConfig.pressureFlushMaxDirtyRegions = Math.max(
                pressureFlushMinDirtyRegions, pressureFlushMaxDirtyRegions);
        IntercoolerConfig.slowIoThresholdMs    = slowIoThresholdMs;
        IntercoolerConfig.diskSpaceWarnGb      = diskSpaceWarnGb;
        IntercoolerConfig.autoRecompressEnabled = autoRecompressEnabled;
        IntercoolerConfig.idleThresholdMinutes  = idleThresholdMinutes;
        IntercoolerConfig.recompressMinFreeRamPercent = recompressMinFreeRamPercent;
        IntercoolerConfig.bulkConvertOnLoad = bulkConvertOnLoad;
        IntercoolerConfig.pruneMaxInhabitedTimeTicks = Math.max(0, pruneMaxInhabitedTimeTicks);
        IntercoolerConfig.pruneMinRegionQuietHours = Math.max(0, pruneMinRegionQuietHours);
        IntercoolerConfig.idleRecompressAlgorithm = normalizeAlgorithm(idleRecompressAlgorithm);
        IntercoolerConfig.backupCompressionAlgorithm = normalizeAlgorithm(backupCompressionAlgorithm);
    }

    /** Intercooler tiering options, pushed separately from update(). */
    public static void setTiering(boolean hotDictionaryEnabled, int coldCompressionLevel,
                                  boolean coldStripLight, int coldThreads) {
        IntercoolerConfig.hotDictionaryEnabled = hotDictionaryEnabled;
        IntercoolerConfig.coldCompressionLevel = Math.max(1, Math.min(22, coldCompressionLevel));
        IntercoolerConfig.coldStripLight = coldStripLight;
        IntercoolerConfig.coldThreads = Math.max(1, Math.min(2, coldThreads));
    }

    /** Cold-tier memory limits (window cap and part size). */
    public static void setColdLimits(int coldWindowLog, int coldSegmentMaxMB) {
        IntercoolerConfig.coldWindowLog = coldWindowLog == 0 ? 0 : Math.max(20, Math.min(27, coldWindowLog));
        IntercoolerConfig.coldSegmentMaxMB = Math.max(8, Math.min(512, coldSegmentMaxMB));
    }

    /** Background cold packing while players are online (1.0.4). */
    public static void setColdWhilePlaying(boolean enabled, int keepHotRadius, int regionQuietMinutes) {
        IntercoolerConfig.coldWhilePlaying = enabled;
        IntercoolerConfig.coldKeepHotRadius = Math.max(0, Math.min(256, keepHotRadius));
        IntercoolerConfig.coldRegionQuietMinutes = Math.max(0, Math.min(1440, regionQuietMinutes));
    }

    /** Pushed separately from update() so existing update(...) callers stay unchanged. */
    public static void setBackupOnConvert(boolean backupOnConvert) {
        IntercoolerConfig.backupOnConvert = backupOnConvert;
    }

    /**
     * Falls back to Zstd for any unrecognized/missing value instead of
     * throwing - a typo'd or stale config value should degrade to the safe,
     * always-available default, not break startup.
     */
    private static String normalizeAlgorithm(String value) {
        if (BROTLI.equalsIgnoreCase(value)) {
            return BROTLI;
        }
        return ZSTD;
    }
}
