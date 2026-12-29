package com.ryanmichalak.intercooler.config;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal Fabric-side config loader with a commented TOML file and one-time
 * migration from the older JSON config.
 */
public final class FabricConfigIO {

    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    private static final String TOML_FILE_NAME = "intercooler-server.toml";
    private static final String LEGACY_JSON_FILE_NAME = "intercooler-server.json";

    private FabricConfigIO() {}

    public static FabricIntercoolerConfig load() {
        Path tomlPath = tomlPath();
        Path legacyJsonPath = legacyJsonPath();
        FabricIntercoolerConfig config = new FabricIntercoolerConfig();
        boolean migratedFromJson = false;

        if (Files.exists(tomlPath)) {
            config = loadToml(tomlPath);
        } else if (Files.exists(legacyJsonPath)) {
            config = loadLegacyJson(legacyJsonPath);
            migratedFromJson = true;
        }

        config.validate();
        if (save(config) && migratedFromJson) {
            deleteLegacyJson(legacyJsonPath);
            IntercoolerRuntime.LOGGER.info(
                    "[Intercooler] Migrated Fabric config from {} to {}.",
                    legacyJsonPath.getFileName(), tomlPath.getFileName());
        }
        return config;
    }

    public static boolean save(FabricIntercoolerConfig config) {
        Path path = tomlPath();
        config.validate();

        List<String> lines = new ArrayList<>();
        lines.add("# Intercooler - server-side settings");
        lines.add("");

        addInt(lines, "compressionLevel", config.compressionLevel,
                "Zstd level for hot writes. Only changed chunks are compressed, each as its",
                "own small frame (about 0.3 ms per chunk at 7). Range: 1-22. Default = 7.");
        addInt(lines, "regionCacheSize", config.regionCacheSize,
                "Maximum number of region files kept open in the cache.",
                "Higher = faster repeated access across many regions.",
                "Lower = less RAM use, but more cache misses and disk reads.");
        addBool(lines, "backupEnabled", config.backupEnabled,
                "Keep a .linear.bak in a backups/ folder next to each region file.");
        addInt(lines, "backupMinChangedChunks", config.backupMinChangedChunks,
                "Minimum unique chunk changes since the last completed backup",
                "before a refresh is allowed.");
        addInt(lines, "backupMinChangedKb", config.backupMinChangedKb,
                "Minimum changed payload volume (KB) since the last completed",
                "backup before a refresh is allowed.");
        addInt(lines, "backupMaxAgeMinutes", config.backupMaxAgeMinutes,
                "Maximum age of a changed backup before it must be refreshed.",
                "Only applies when backupEnabled = true.");
        addInt(lines, "backupQuietSeconds", config.backupQuietSeconds,
                "Region quiet time required before a backup refresh is allowed.",
                "Set to 0 to disable the quiet-time check.");
        addInt(lines, "regionsPerSaveTick", config.regionsPerSaveTick,
                "Maximum dirty regions submitted to the background flush executor",
                "per server tick during a world save.",
                "Higher drains backlog faster, but increases save-time work.");
        addInt(lines, "confirmWindowSeconds", config.confirmWindowSeconds,
                "Confirmation window shared by prune-chunks and sync-backups.",
                "Commands must be confirmed again after this many seconds.");
        addInt(lines, "pressureFlushMinDirtyRegions", config.pressureFlushMinDirtyRegions,
                "Lower bound for the dynamic pressure-flush dirty-region target.",
                "Smaller values make pressure flushing kick in more aggressively.");
        addInt(lines, "pressureFlushMaxDirtyRegions", config.pressureFlushMaxDirtyRegions,
                "Upper bound for the dynamic pressure-flush dirty-region target.",
                "Larger values allow more backlog before pressure flushing ramps up.");
        addInt(lines, "slowIoThresholdMs", config.slowIoThresholdMs,
                "Warn in the log if a region read or write takes longer than",
                "this many milliseconds. Set to -1 to disable.");
        addInt(lines, "diskSpaceWarnGb", config.diskSpaceWarnGb,
                "Warn before writing if free disk space falls below this value (GB).",
                "Set to -1 to disable.");
        addBool(lines, "autoRecompressEnabled", config.autoRecompressEnabled,
                "Enable automatic idle recompression after the server has had",
                "no chunk I/O for the configured threshold.",
                "Manual /intercooler afk-compress still works when this is false.");
        addInt(lines, "idleThresholdMinutes", config.idleThresholdMinutes,
                "Minutes with no chunk I/O before automatic recompression may start.",
                "Only applies when autoRecompressEnabled = true.");
        addInt(lines, "recompressMinFreeRamPercent", config.recompressMinFreeRamPercent,
                "Minimum available JVM heap headroom required during recompression.",
                "If the worker drops below this percent it pauses for a few minutes",
                "before trying again.");
        addBool(lines, "bulkConvertOnLoad", config.bulkConvertOnLoad,
                "If true, converts every legacy .mca file in the world to .linear",
                "immediately on startup, before the world becomes joinable.",
                "If false, conversion still happens automatically for the whole world,",
                "but runs in the background after the server has finished starting,",
                "so players can join immediately.");
        addInt(lines, "pruneMaxInhabitedTimeTicks", config.pruneMaxInhabitedTimeTicks,
                "Maximum cumulative InhabitedTime (in ticks) a chunk can have and still",
                "be eligible for /intercooler prune-chunks. A single flythrough is",
                "roughly 20-100 ticks; a repeatedly-visited chunk accumulates well",
                "past this.",
                "Default = 1200 (about 1 minute of cumulative loaded time)");
        addInt(lines, "pruneMinRegionQuietHours", config.pruneMinRegionQuietHours,
                "Hours a region file must have no writes before its chunks become",
                "eligible for pruning. Protects areas someone is actively playing near.",
                "Set to 0 to disable this check.",
                "Default = 12");
        addString(lines, "idleRecompressAlgorithm", config.idleRecompressAlgorithm,
                "Which algorithm the idle/AFK recompressor uses for cold storage: zstd or brotli.",
                "Brotli produces smaller files but is much slower.",
                "Default = zstd");
        addString(lines, "backupCompressionAlgorithm", config.backupCompressionAlgorithm,
                "Which algorithm backups (.linear.bak files) use: zstd or brotli.",
                "Default = zstd");
        addBool(lines, "backupOnConvert", config.backupOnConvert,
                "If true, a .linear.bak backup is queued right after each region is",
                "converted from .mca. If false, conversion skips backups (less CPU and disk work);",
                "the backup is created the next time that region is saved after a change.",
                "Only applies when backupEnabled = true.",
                "Default = true");

        addBool(lines, "hotDictionary", config.hotDictionary,
                "Compress hot chunk frames with the built-in TTD-trained zstd dictionary.",
                "Default = true");
        addInt(lines, "coldCompressionLevel", config.coldCompressionLevel,
                "Zstd level for cold (idle) recompression of whole regions. Range: 1-22.",
                "19 is within a few percent of 22 at about a third of the CPU time.",
                "Default = 19");
        addInt(lines, "coldWindowLog", config.coldWindowLog,
                "Caps how far back cold compression looks for repeats, as a power of two",
                "(23 = 8 MB). Limits native (off-heap) memory, which levels 20-22 otherwise",
                "push to about 1 GB per thread. Files stay readable by every zstd decoder.",
                "Range: 20-27, or 0 to let zstd choose. Default = 23");
        addInt(lines, "coldPieceMB", config.coldPieceMB,
                "Chunk data (MB) packed together in one piece of a cold region file. Loading a",
                "chunk unpacks only its own piece, so small pieces load faster and need less",
                "memory; big ones are slightly smaller on disk (64 instead of 4 saves about 3%).",
                "Replaces coldSegmentMaxMB. Range: 1-512. Default = 4");
        addBool(lines, "coldStripLight", config.coldStripLight,
                "Drop stored light when you start a cold run yourself (/intercooler cold). Saves about",
                "a fifth, but the game must recalculate the light of every such chunk the first time",
                "it loads. The automatic runs always keep light.",
                "Default = false");
        addInt(lines, "coldThreads", config.coldThreads,
                "Low-priority threads for cold recompression. Range: 1-2.",
                "Default = 1");
        addInt(lines, "coldFullSpeedThreads", config.coldFullSpeedThreads,
                "Region files packed at once when a run is started by command and nobody is online.",
                "0 = all CPU cores but one, 1 = one at a time. Range: 0-32. Default = 0");
        addBool(lines, "coldWhilePlaying", config.coldWhilePlaying,
                "Pack quiet regions into the cold tier in the background while players are online,",
                "instead of only after the whole server has had no chunk activity for idleThresholdMinutes.",
                "Chunks within coldKeepHotRadius of a player stay hot. Default = true");
        addInt(lines, "coldKeepHotRadius", config.coldKeepHotRadius,
                "Chunks within this many chunks of any online player stay hot when regions are packed",
                "cold (also the default for /intercooler cold). Range: 0-256. Default = 20");
        addInt(lines, "coldRegionQuietMinutes", config.coldRegionQuietMinutes,
                "While players are online, only regions nobody wrote to for this many minutes are packed.",
                "Range: 0-1440. Default = 10");

        try {
            Files.createDirectories(path.getParent());
            Files.write(path, lines);
            return true;
        } catch (IOException e) {
            IntercoolerRuntime.LOGGER.warn(
                    "[Intercooler] Failed to write Fabric config {}: {}",
                    path.getFileName(), e.getMessage());
            return false;
        }
    }

    private static FabricIntercoolerConfig loadToml(Path path) {
        FabricIntercoolerConfig config = new FabricIntercoolerConfig();
        try {
            for (String rawLine : Files.readAllLines(path)) {
                String line = stripComment(rawLine).trim();
                if (line.isEmpty()) continue;

                int equals = line.indexOf('=');
                if (equals <= 0) continue;

                String key = line.substring(0, equals).trim();
                String value = line.substring(equals + 1).trim();

                switch (key) {
                    case "compressionLevel" -> config.compressionLevel = parseInt(key, value, config.compressionLevel);
                    case "regionCacheSize" -> config.regionCacheSize = parseInt(key, value, config.regionCacheSize);
                    case "backupEnabled" -> config.backupEnabled = parseBoolean(key, value, config.backupEnabled);
                    case "backupMinChangedChunks" -> config.backupMinChangedChunks = parseInt(key, value, config.backupMinChangedChunks);
                    case "backupMinChangedKb" -> config.backupMinChangedKb = parseInt(key, value, config.backupMinChangedKb);
                    case "backupMaxAgeMinutes" -> config.backupMaxAgeMinutes = parseInt(key, value, config.backupMaxAgeMinutes);
                    case "backupQuietSeconds" -> config.backupQuietSeconds = parseInt(key, value, config.backupQuietSeconds);
                    case "regionsPerSaveTick" -> config.regionsPerSaveTick = parseInt(key, value, config.regionsPerSaveTick);
                    case "confirmWindowSeconds" -> config.confirmWindowSeconds = parseInt(key, value, config.confirmWindowSeconds);
                    case "pressureFlushMinDirtyRegions" -> config.pressureFlushMinDirtyRegions = parseInt(key, value, config.pressureFlushMinDirtyRegions);
                    case "pressureFlushMaxDirtyRegions" -> config.pressureFlushMaxDirtyRegions = parseInt(key, value, config.pressureFlushMaxDirtyRegions);
                    case "slowIoThresholdMs" -> config.slowIoThresholdMs = parseInt(key, value, config.slowIoThresholdMs);
                    case "diskSpaceWarnGb" -> config.diskSpaceWarnGb = parseInt(key, value, config.diskSpaceWarnGb);
                    case "autoRecompressEnabled" -> config.autoRecompressEnabled = parseBoolean(key, value, config.autoRecompressEnabled);
                    case "idleThresholdMinutes" -> config.idleThresholdMinutes = parseInt(key, value, config.idleThresholdMinutes);
                    case "recompressMinFreeRamPercent" -> config.recompressMinFreeRamPercent = parseInt(key, value, config.recompressMinFreeRamPercent);
                    case "bulkConvertOnLoad" -> config.bulkConvertOnLoad = parseBoolean(key, value, config.bulkConvertOnLoad);
                    case "pruneMaxInhabitedTimeTicks" -> config.pruneMaxInhabitedTimeTicks = parseInt(key, value, config.pruneMaxInhabitedTimeTicks);
                    case "pruneMinRegionQuietHours" -> config.pruneMinRegionQuietHours = parseInt(key, value, config.pruneMinRegionQuietHours);
                    case "idleRecompressAlgorithm" -> config.idleRecompressAlgorithm = parseAlgorithm(key, value, config.idleRecompressAlgorithm);
                    case "backupCompressionAlgorithm" -> config.backupCompressionAlgorithm = parseAlgorithm(key, value, config.backupCompressionAlgorithm);
                    case "backupOnConvert" -> config.backupOnConvert = parseBoolean(key, value, config.backupOnConvert);
                    case "hotDictionary" -> config.hotDictionary = parseBoolean(key, value, config.hotDictionary);
                    case "coldCompressionLevel" -> config.coldCompressionLevel = parseInt(key, value, config.coldCompressionLevel);
                    case "coldStripLight" -> config.coldStripLight = parseBoolean(key, value, config.coldStripLight);
                    case "coldThreads" -> config.coldThreads = parseInt(key, value, config.coldThreads);
                    case "coldFullSpeedThreads" -> config.coldFullSpeedThreads = parseInt(key, value, config.coldFullSpeedThreads);
                    case "coldWindowLog" -> config.coldWindowLog = parseInt(key, value, config.coldWindowLog);
                    case "coldPieceMB" -> config.coldPieceMB = parseInt(key, value, config.coldPieceMB);
                    case "coldWhilePlaying" -> config.coldWhilePlaying = parseBoolean(key, value, config.coldWhilePlaying);
                    case "coldKeepHotRadius" -> config.coldKeepHotRadius = parseInt(key, value, config.coldKeepHotRadius);
                    case "coldRegionQuietMinutes" -> config.coldRegionQuietMinutes = parseInt(key, value, config.coldRegionQuietMinutes);
                    default -> {}
                }
            }
        } catch (IOException e) {
            IntercoolerRuntime.LOGGER.warn(
                    "[Intercooler] Failed to read Fabric config {}: {}. Using defaults.",
                    path.getFileName(), e.getMessage());
        }
        return config;
    }

    private static FabricIntercoolerConfig loadLegacyJson(Path path) {
        FabricIntercoolerConfig config = new FabricIntercoolerConfig();
        try (Reader reader = Files.newBufferedReader(path)) {
            FabricIntercoolerConfig loaded = GSON.fromJson(reader, FabricIntercoolerConfig.class);
            if (loaded != null) {
                config = loaded;
            }
        } catch (IOException | JsonParseException e) {
            IntercoolerRuntime.LOGGER.warn(
                    "[Intercooler] Failed to read legacy Fabric config {}: {}. Using defaults.",
                    path.getFileName(), e.getMessage());
        }
        return config;
    }

    private static String stripComment(String line) {
        int commentIdx = line.indexOf('#');
        return commentIdx >= 0 ? line.substring(0, commentIdx) : line;
    }

    private static int parseInt(String key, String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            IntercoolerRuntime.LOGGER.warn(
                    "[Intercooler] Invalid integer for Fabric config key {}: {}. Keeping {}.",
                    key, value, fallback);
            return fallback;
        }
    }

    private static boolean parseBoolean(String key, String value, boolean fallback) {
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;

        IntercoolerRuntime.LOGGER.warn(
                "[Intercooler] Invalid boolean for Fabric config key {}: {}. Keeping {}.",
                key, value, fallback);
        return fallback;
    }

    private static String parseAlgorithm(String key, String value, String fallback) {
        if ("zstd".equalsIgnoreCase(value) || "brotli".equalsIgnoreCase(value)) {
            return value.toLowerCase(java.util.Locale.ROOT);
        }
        IntercoolerRuntime.LOGGER.warn(
                "[Intercooler] Invalid value for Fabric config key {}: {} (must be zstd or brotli). Keeping {}.",
                key, value, fallback);
        return fallback;
    }

    private static void addInt(List<String> lines, String key, int value, String... comments) {
        addComments(lines, comments);
        lines.add(key + " = " + value);
        lines.add("");
    }

    private static void addBool(List<String> lines, String key, boolean value, String... comments) {
        addComments(lines, comments);
        lines.add(key + " = " + value);
        lines.add("");
    }

    private static void addString(List<String> lines, String key, String value, String... comments) {
        addComments(lines, comments);
        lines.add(key + " = " + value);
        lines.add("");
    }

    private static void addComments(List<String> lines, String... comments) {
        for (String comment : comments) {
            lines.add("# " + comment);
        }
    }

    private static Path tomlPath() {
        return FabricLoader.getInstance().getConfigDir().resolve(TOML_FILE_NAME);
    }

    private static Path legacyJsonPath() {
        return FabricLoader.getInstance().getConfigDir().resolve(LEGACY_JSON_FILE_NAME);
    }

    private static void deleteLegacyJson(Path legacyJsonPath) {
        try {
            Files.deleteIfExists(legacyJsonPath);
        } catch (IOException e) {
            IntercoolerRuntime.LOGGER.warn(
                    "[Intercooler] Failed to delete legacy Fabric config {} after migration: {}",
                    legacyJsonPath.getFileName(), e.getMessage());
        }
    }
}
