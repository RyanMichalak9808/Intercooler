package com.ryanmichalak.intercooler.command;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import com.ryanmichalak.intercooler.IntercoolerStats;
import com.ryanmichalak.intercooler.CpuLoadSampler;
import com.ryanmichalak.intercooler.StoragePolicyManager;
import com.ryanmichalak.intercooler.config.IntercoolerConfig;
import com.ryanmichalak.intercooler.linear.IdleRecompressor;
import com.ryanmichalak.intercooler.linear.LinearExporter;
import com.ryanmichalak.intercooler.linear.LinearRegionFile;
import com.ryanmichalak.intercooler.linear.CompressionAlgorithm;
import com.ryanmichalak.intercooler.linear.AtomicFiles;
import com.ryanmichalak.intercooler.linear.DHPregenMonitor;
import com.ryanmichalak.intercooler.linear.RegionTierScanner;
import com.ryanmichalak.intercooler.minecraftapi.ArgumentCompat;
import com.ryanmichalak.intercooler.minecraftapi.CommandPermissionCompat;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.phys.Vec3;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.server.level.ServerLevel;

import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

public final class IntercoolerCommandRegistrar {

    private IntercoolerCommandRegistrar() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher,
                                Predicate<CommandSourceStack> permissionCheck) {

        dispatcher.register(
                Commands.literal("intercooler")
                        .requires(CommandPermissionCompat.adapt(permissionCheck))
                        .then(Commands.literal("cache_info")
                                .executes(IntercoolerCommandRegistrar::executeInfo))
                        .then(Commands.literal("storage")
                                .executes(IntercoolerCommandRegistrar::executeStorage))
                        .then(Commands.literal("health")
                                .executes(IntercoolerCommandRegistrar::executeHealth)
                                .then(Commands.literal("debug")
                                        .executes(IntercoolerCommandRegistrar::executeHealthDebug)))
                        .then(Commands.literal("pos")
                                .executes(IntercoolerCommandRegistrar::executePos))
                        .then(Commands.literal("verify")
                                .executes(IntercoolerCommandRegistrar::executeVerify)
                                .then(Commands.literal("deep")
                                        .executes(IntercoolerCommandRegistrar::executeVerifyDeep)))
                        .then(Commands.literal("prune-chunks")
                                .executes(IntercoolerCommandRegistrar::executePruneChunks)
                                .then(Commands.literal("confirm")
                                        .executes(IntercoolerCommandRegistrar::executePruneChunksConfirm)))
                        .then(Commands.literal("sync-backups")
                                .executes(IntercoolerCommandRegistrar::executeSyncBackups)
                                .then(Commands.literal("confirm")
                                        .executes(IntercoolerCommandRegistrar::executeSyncBackupsConfirm)))
                        .then(Commands.literal("save-all")
                                .executes(IntercoolerCommandRegistrar::executeSaveAll)
                                .then(Commands.argument("zstdLevel", ArgumentCompat.integer(1, 22))
                                        .executes(IntercoolerCommandRegistrar::executeSaveAllWithLevel)))
                        .then(Commands.literal("clear-cache")
                                .executes(IntercoolerCommandRegistrar::executeClearCache))
                        .then(Commands.literal("bench")
                                .executes(IntercoolerCommandRegistrar::executeBench)
                                .then(Commands.literal("debug")
                                        .executes(IntercoolerCommandRegistrar::executeBenchDebug))
                                .then(Commands.literal("reset")
                                        .executes(IntercoolerCommandRegistrar::executeBenchReset)))
                        .then(Commands.literal("afk-compress")
                                .executes(IntercoolerCommandRegistrar::executeAfkCompressStatus)
                                .then(Commands.literal("zstd")
                                        .then(Commands.literal("start")
                                                .executes(ctx -> executeAfkCompressStart(
                                                        ctx, CompressionAlgorithm.Algorithm.ZSTD, null))
                                                .then(Commands.argument("dimension", ArgumentCompat.dimension())
                                                        .executes(ctx -> executeAfkCompressStart(
                                                                ctx, CompressionAlgorithm.Algorithm.ZSTD,
                                                                DimensionArgument.getDimension(ctx, "dimension"))))))
                                .then(Commands.literal("brotli")
                                        .then(Commands.literal("start")
                                                .executes(ctx -> executeAfkCompressStart(
                                                        ctx, CompressionAlgorithm.Algorithm.BROTLI, null))
                                                .then(Commands.argument("dimension", ArgumentCompat.dimension())
                                                        .executes(ctx -> executeAfkCompressStart(
                                                                ctx, CompressionAlgorithm.Algorithm.BROTLI,
                                                                DimensionArgument.getDimension(ctx, "dimension"))))))
                                .then(Commands.literal("stop")
                                        .executes(IntercoolerCommandRegistrar::executeAfkCompressStop)))
                        .then(Commands.literal("cold")
                                .executes(ctx -> executeCold(ctx, IntercoolerConfig.getColdKeepHotRadius(), null))
                                .then(Commands.literal("stop")
                                        .executes(IntercoolerCommandRegistrar::executeAfkCompressStop))
                                .then(Commands.argument("radius", ArgumentCompat.integer(0, 256))
                                        .executes(ctx -> executeCold(ctx,
                                                IntegerArgumentType.getInteger(ctx, "radius"), null))
                                        .then(Commands.argument("dimension", ArgumentCompat.dimension())
                                                .executes(ctx -> executeCold(ctx,
                                                        IntegerArgumentType.getInteger(ctx, "radius"),
                                                        DimensionArgument.getDimension(ctx, "dimension"))))))
                        .then(Commands.literal("pin")
                                .executes(IntercoolerCommandRegistrar::executePinHere)
                                .then(Commands.argument("rx", ArgumentCompat.integer())
                                        .then(Commands.argument("rz", ArgumentCompat.integer())
                                                .executes(IntercoolerCommandRegistrar::executePinCoords))))
                        .then(Commands.literal("unpin")
                                .executes(IntercoolerCommandRegistrar::executeUnpinHere)
                                .then(Commands.argument("rx", ArgumentCompat.integer())
                                        .then(Commands.argument("rz", ArgumentCompat.integer())
                                                .executes(IntercoolerCommandRegistrar::executeUnpinCoords))))
                        .then(Commands.literal("pins")
                                .executes(IntercoolerCommandRegistrar::executeListPins))
                        .then(Commands.literal("export-mca")
                                .executes(IntercoolerCommandRegistrar::executeExportStatus)
                                .then(Commands.literal("start")
                                        .executes(IntercoolerCommandRegistrar::executeExportStart))
                                .then(Commands.literal("stop")
                                        .executes(IntercoolerCommandRegistrar::executeExportStop)))
                        .then(Commands.literal("graph")
                                .executes(IntercoolerCommandRegistrar::executeGraphStatus)
                                .then(Commands.literal("stop")
                                    .executes(IntercoolerCommandRegistrar::executeGraphStop))
                                .then(Commands.literal("status")
                                    .executes(IntercoolerCommandRegistrar::executeGraphStatus))
                                .then(Commands.argument("args", ArgumentCompat.greedyString())
                                    .suggests(ArgumentCompat.suggestions(IntercoolerCommandRegistrar::suggestGraphArgs))
                                    .executes(IntercoolerCommandRegistrar::executeGraph)))
        );
    }

    private static String rawArgumentText(CommandContext<CommandSourceStack> ctx, String argumentName) {
        for (var parsedNode : ctx.getNodes()) {
            if (parsedNode.getNode().getName().equals(argumentName)) {
                return parsedNode.getRange().get(ctx.getInput());
            }
        }
        return null;
    }

    // ---------------------------------------------------------------------------
    // /intercooler pos
    // ---------------------------------------------------------------------------
    private static int executePos(CommandContext<CommandSourceStack> ctx) {
        Vec3 pos    = ctx.getSource().getPosition();
        int blockX  = (int) Math.floor(pos.x);
        int blockZ  = (int) Math.floor(pos.z);
        int chunkX  = blockX >> 4;
        int chunkZ  = blockZ >> 4;
        int regionX = chunkX >> 5;
        int regionZ = chunkZ >> 5;
        int localX  = chunkX & 31;
        int localZ  = chunkZ & 31;

        String  fileName = "r." + regionX + "." + regionZ + ".linear";
        boolean isOpen   = LinearRegionFile.ALL_OPEN.stream()
                .anyMatch(r -> r.regionX == regionX && r.regionZ == regionZ);
        String status = isOpen ? "§acached" : "§7not in cache";

        final String msg =
                "§6[Intercooler] Current Position\n"
                        + "§7  Block  : §f" + blockX + ", " + (int) Math.floor(pos.y) + ", " + blockZ + "\n"
                        + "§7  Chunk  : §f" + chunkX + ", " + chunkZ
                        + " §8(local " + localX + ", " + localZ + " within region)\n"
                        + "§7  Region : §f" + fileName + " §8[" + status + "§8]";

        ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
        return 1;
    }

    // ---------------------------------------------------------------------------
    // /intercooler cache_info
    // ---------------------------------------------------------------------------
    private static int executeInfo(CommandContext<CommandSourceStack> ctx) {
        int  open  = 0;
        int  dirty = 0;
        long bytes = 0;

        for (LinearRegionFile region : LinearRegionFile.ALL_OPEN) {
            open++;
            if (region.isDirty()) dirty++;
            bytes += region.estimateRamBytes();
        }

        final String msg = "§6[Intercooler] Cache Info\n"
                + "§7  Open regions : §f" + open  + "\n"
                + "§7  Dirty regions: §f" + dirty + "\n"
                + "§7  Chunk RAM est: §f" + String.format("%.2f MB", bytes / (1024.0 * 1024.0)) + "\n"
                + "§8  (What the open regions hold: compressed chunks, plus a little still waiting to be packed)";
        ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
        return open;
    }

    // ---------------------------------------------------------------------------
    // /intercooler storage
    // ---------------------------------------------------------------------------
    private static int executeStorage(CommandContext<CommandSourceStack> ctx) {
        MinecraftServer server    = ctx.getSource().getServer();
        Path            worldRoot = IntercoolerRuntime.resolveWorldRoot(server);

        long[] linBytes = {0}, linCount = {0};
        long[] bakBytes = {0}, bakCount = {0};

        try (Stream<Path> stream = Files.walk(worldRoot)) {
            stream.filter(Files::isRegularFile).forEach(p -> {
                String name = p.getFileName().toString();
                try {
                    if (name.endsWith(".linear.bak")) {
                        bakBytes[0] += Files.size(p); bakCount[0]++;
                    } else if (name.endsWith(".linear")) {
                        linBytes[0] += Files.size(p); linCount[0]++;
                    }
                } catch (IOException ignored) {}
            });
        } catch (IOException e) {
            ctx.getSource().sendFailure(Component.literal(
                    "[Intercooler] Could not walk world directory: " + e.getMessage()));
            return 0;
        }

        final String msg = "§6[Intercooler] Storage Info\n"
                + "§7  .linear files : §f" + linCount[0] + " (" + fmtSize(linBytes[0]) + ")\n"
                + "§7  .linear.bak   : §f" + bakCount[0] + " (" + fmtSize(bakBytes[0]) + ")\n"
                + "§7  Total on disk : §f" + fmtSize(linBytes[0] + bakBytes[0]);
        ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
        return (int) Math.min(linCount[0], Integer.MAX_VALUE);
    }

    // ---------------------------------------------------------------------------
    // /intercooler health
    // ---------------------------------------------------------------------------
    private static int executeHealth(CommandContext<CommandSourceStack> ctx) {
        StoragePolicyManager.PolicyDebugSnapshot policy = StoragePolicyManager.debugSnapshot();
        String msg = "§6[Intercooler] Storage Health\n"
                + "§7  Mode: §f" + policy.compressionMode()
                + "§7  Profile: §f" + policy.loadProfile()
                + "§7  Compression: §f" + policy.compressionLevel()
                + "§7  Flush budget: §f" + policy.flushBudgetPerTick() + "/tick\n"
                + "§7  Quietness: §f" + fmtPercent(policy.quietnessScore())
                + "§7  Pressure: §f" + fmtPercent(policy.pressureScore())
                + "§7  Tick strain: §f" + fmtPercent(policy.tickStrain())
                + "§7  Cache churn: §f" + fmtScore(policy.cacheChurnScore())
                + "§7  Idle for: §f" + fmtDuration(policy.idleForMs()) + "\n"
                + "§7  Maintenance: "
                + (policy.maintenanceAllowed() ? "§aallowed" : "§edeferred")
                + "§7  Budget: §f" + policy.maintenanceBudgetFiles() + " file(s)"
                + "§7  Backlog: §f" + policy.backlog() + "\n"
                + "§7  Debt total: §f" + fmtScore(policy.maintenanceDebtScore())
                + "§7  Compression: §f" + fmtScore(policy.compressionDebtScore())
                + "§7  Backup: §f" + fmtScore(policy.backupDebtScore())
                + "§7  Dirty: §f" + fmtScore(policy.dirtyDebtScore()) + "\n"
                + "§7  Writes: §f" + String.format("%.1f/s", policy.chunkWriteRate())
                + "§7  Flush latency: §f" + String.format("%.1f ms", policy.flushLatencyMs()) + "\n"
                + "§7  Region heat: §f" + policy.hotRegions() + " hot"
                + "§7, §f" + policy.coldRegions() + " cold"
                + "§7, §f" + policy.trackedRegions() + " tracked\n"
                + "§7  Pins: §f" + policy.pinnedRegionCount()
                + "§7  Resident hot set: §f" + policy.residentHotSet() + "\n"
                + "§7  Resident cache: budget §f" + fmtSize(policy.residentBudgetBytes())
                + "§7  target §f" + fmtSize(policy.residentTargetBytes())
                + "§7  trims §f" + policy.residentTrimRuns()
                + "§7  evicted §f" + policy.residentTrimmedRegions()
                + "§7  freed §f" + fmtSize(policy.residentTrimmedBytes()) + "\n"
                + healthRuntimeLines()
                + healthTierLines(ctx);
        ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
        return 1;
    }

    /** CPU and rename-retry counters for /intercooler health. */
    private static String healthRuntimeLines() {
        CpuLoadSampler.CpuLoad cpu = CpuLoadSampler.sample();
        Runtime rt = Runtime.getRuntime();
        long used = rt.totalMemory() - rt.freeMemory();
        return "§7  CPU: §f" + CpuLoadSampler.CpuLoad.pct(cpu.process()) + "§7 process, §f"
                + CpuLoadSampler.CpuLoad.pct(cpu.system()) + "§7 system"
                + "§7  Heap: §f" + fmtSize(used) + "§7 / §f" + fmtSize(rt.maxMemory())
                + "§7  Pregen: §f" + (DHPregenMonitor.isPregenActive() ? "active" : "no") + "\n"
                + "§7  Locked renames: retried §f" + AtomicFiles.commitRetries()
                + "§7  recovered §f" + AtomicFiles.commitsRecovered()
                + "§7  failed §f" + AtomicFiles.commitsFailed() + "\n";
    }

    /**
     * Hot vs cold tier breakdown from the cached header scan. A stale or
     * missing scan is refreshed in the background; run the command again to
     * see the new numbers.
     */
    private static String healthTierLines(CommandContext<CommandSourceStack> ctx) {
        Path root = IntercoolerRuntime.getWorldRoot();
        if (root == null) root = IntercoolerRuntime.resolveWorldRoot(ctx.getSource().getServer());
        RegionTierScanner.refreshAsync(root, RegionTierScanner.MAX_AGE_MS);
        RegionTierScanner.Result t = RegionTierScanner.last();
        if (t == null) {
            return "§7  Tiers: §escanning region headers, run §f/intercooler health§e again in a few seconds";
        }
        long age = System.currentTimeMillis() - t.scannedAtMs();
        StringBuilder sb = new StringBuilder();
        sb.append("§6  Tiers §8(").append(t.totalRegions()).append(" region files, ")
                .append(fmtSize(t.totalBytes())).append(", scanned ").append(fmtDuration(age)).append(" ago")
                .append(RegionTierScanner.isScanning() ? ", refreshing" : "").append(")\n");
        sb.append("§7  Hot: §f").append(t.hotRegions()).append("§7 (").append(fmtSize(t.hotBytes())).append(")")
                .append("§7  Mixed: §f").append(t.mixedRegions()).append("§7 (").append(fmtSize(t.mixedBytes())).append(")")
                .append("§7  Cold: §f").append(t.coldRegions()).append("§7 (").append(fmtSize(t.coldBytes())).append(")");
        if (t.legacyRegions() > 0) {
            sb.append("§7  Legacy: §f").append(t.legacyRegions()).append("§7 (").append(fmtSize(t.legacyBytes())).append(")");
        }
        sb.append("\n§7  Chunks: §f").append(t.coldChunks()).append("§7 cold / §f").append(t.hotChunks())
                .append("§7 hot (§f").append(fmtPercent(t.coldChunkShare())).append("§7 cold)")
                .append("§7  Hot levels: §f").append(t.hotLevelSummary()).append("\n");
        sb.append("§7  Est. savings left from cold recompression: §a~").append(fmtSize(t.estimatedSavingsBytes()))
                .append(t.coldRatioMeasured()
                        ? "§8 (cold/hot ratio " + String.format(java.util.Locale.ROOT, "%.2f", t.coldToHot()) + " measured on this world)"
                        : "§8 (benchmark ratio, too little cold data here yet)");
        if (t.unreadable() > 0) sb.append("\n§e  ").append(t.unreadable()).append(" file(s) could not be read; try /intercooler verify");
        return sb.toString();
    }

    private static int executeHealthDebug(CommandContext<CommandSourceStack> ctx) {
        StoragePolicyManager.PolicyDebugSnapshot policy = StoragePolicyManager.debugSnapshot();
        String msg = "§6[Intercooler] Storage Health §8(debug)\n"
                + "§7  Last policy change: §f" + fmtSince(policy.lastTransitionAtMs())
                + "§7  " + policy.lastTransitionSummary() + "\n"
                + "§8  " + policy.lastTransitionDetail() + "\n"
                + "§7  Recompress status: §f" + (IdleRecompressor.isRunning() ? "running" : "idle")
                + "§7  Manual: §f" + IdleRecompressor.isManual()
                + "§7  Last decision: §f" + fmtSince(IdleRecompressor.lastDecisionAtMs())
                + "§7  " + IdleRecompressor.lastDecisionSummary() + "\n"
                + "§8  " + IdleRecompressor.lastDecisionDetail() + "\n"
                + "§7  Files scanned: §f" + IdleRecompressor.filesScanned()
                + "§7  Upgraded: §f" + IdleRecompressor.filesRecompressed()
                + "§7  Unstable skipped: §f" + IdleRecompressor.filesUnstableSkipped()
                + "§7  Low-RAM pauses: §f" + IdleRecompressor.lowRamPauses() + "\n"
                + "§7  Quietness: §f" + fmtPercent(policy.quietnessScore())
                + "§7  Pressure: §f" + fmtPercent(policy.pressureScore())
                + "§7  Tick strain: §f" + fmtPercent(policy.tickStrain())
                + "§7  Churn: §f" + fmtScore(policy.cacheChurnScore()) + "\n"
                + "§7  Debt: total §f" + fmtScore(policy.maintenanceDebtScore())
                + "§7  comp §f" + fmtScore(policy.compressionDebtScore())
                + "§7  backup §f" + fmtScore(policy.backupDebtScore())
                + "§7  dirty §f" + fmtScore(policy.dirtyDebtScore()) + "\n"
                + "§7  Profile: §f" + policy.loadProfile()
                + "§7  Mode: §f" + policy.compressionMode()
                + "§7  Flush: §f" + policy.flushBudgetPerTick()
                + "§7  Maint budget: §f" + policy.maintenanceBudgetFiles() + "\n"
                + "§7  Resident target: §f" + fmtSize(policy.residentTargetBytes())
                + "§7  Hot set: §f" + policy.residentHotSet()
                + "§7  Pins: §f" + policy.pinnedRegionCount() + "\n"
                + "§7  Cache evictions: idle-far §f" + IntercoolerRuntime.evictionsIdleFar()
                + "§7  idle-near §f" + IntercoolerRuntime.evictionsIdleNear()
                + "§7  fallback §f" + IntercoolerRuntime.evictionsFallback();
        ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
        return 1;
    }

    // ---------------------------------------------------------------------------
    // /intercooler verify
    // ---------------------------------------------------------------------------
    private static int executeVerify(CommandContext<CommandSourceStack> ctx) {
        return runVerify(ctx, false);
    }

    private static int executeVerifyDeep(CommandContext<CommandSourceStack> ctx) {
        return runVerify(ctx, true);
    }

    private static int runVerify(CommandContext<CommandSourceStack> ctx, boolean deep) {
        MinecraftServer    server    = ctx.getSource().getServer();
        Path               worldRoot = IntercoolerRuntime.resolveWorldRoot(server);
        CommandSourceStack source    = ctx.getSource();

        source.sendSuccess(() -> Component.literal(
                "§6[Intercooler] Starting" + (deep ? " deep" : "") + " region verification"
                        + " — results will appear here."), false);

        Thread verifyThread = new Thread(() -> {
            long startNs = System.nanoTime();
            List<Path> liveFiles = new ArrayList<>();
            List<Path> backupFiles = new ArrayList<>();
            try (Stream<Path> stream = Files.walk(worldRoot)) {
                stream.filter(Files::isRegularFile).forEach(p -> {
                    String name = p.getFileName().toString();
                    if (name.endsWith(".linear")) {
                        liveFiles.add(p);
                    } else if (name.endsWith(".linear.bak")) {
                        backupFiles.add(p);
                    }
                });
            } catch (IOException e) {
                sendFromThread(source, "§c[Intercooler] Verify failed — could not walk world: " + e.getMessage());
                return;
            }

            if (liveFiles.isEmpty() && backupFiles.isEmpty()) {
                sendFromThread(source, "§e[Intercooler] No .linear or .linear.bak files found to verify.");
                return;
            }

            IntercoolerRuntime.LOGGER.info(
                    "[Intercooler] Verify{} started: {} live region file(s), {} backup file(s).",
                    deep ? " (deep)" : "", liveFiles.size(), backupFiles.size());

            VerifyTally live = verifyBatch(source, liveFiles, deep, "live");
            VerifyTally backups = verifyBatch(source, backupFiles, deep, "backup");

            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            long totalBytes = live.bytesScanned + backups.bytesScanned;

            StringBuilder summary = new StringBuilder("§6[Intercooler] Verify")
                    .append(deep ? " (deep)" : "").append(" complete in ").append(fmtDuration(elapsedMs))
                    .append(":\n")
                    .append("§7  Live regions   : §f").append(live.ok).append("§7/§f").append(live.total)
                    .append(" OK");
            if (live.corrupt > 0) summary.append(" §c(").append(live.corrupt).append(" corrupt)");
            if (live.noCRC > 0) summary.append(" §e(").append(live.noCRC).append(" without checksum)");
            summary.append('\n');

            if (backups.total > 0) {
                summary.append("§7  Backups        : §f").append(backups.ok).append("§7/§f").append(backups.total)
                        .append(" OK");
                if (backups.corrupt > 0) summary.append(" §c(").append(backups.corrupt).append(" corrupt)");
                if (backups.noCRC > 0) summary.append(" §e(").append(backups.noCRC).append(" without checksum)");
                summary.append('\n');
            }

            summary.append("§7  Data scanned   : §f").append(fmtSize(totalBytes));
            if (deep) {
                int deepCorruptChunks = live.corruptChunks + backups.corruptChunks;
                summary.append("\n§7  Chunks parsed  : §f").append(live.chunksParsed + backups.chunksParsed);
                if (deepCorruptChunks > 0) {
                    summary.append(" §c(").append(deepCorruptChunks).append(" corrupt chunk(s) found)");
                }
            }

            String summaryText = summary.toString();
            sendFromThread(source, summaryText);
            IntercoolerRuntime.LOGGER.info(
                    "[Intercooler] Verify{} summary: live {}/{} ok ({} corrupt, {} no-CRC), "
                            + "backups {}/{} ok ({} corrupt, {} no-CRC), {} scanned in {}ms.",
                    deep ? " (deep)" : "",
                    live.ok, live.total, live.corrupt, live.noCRC,
                    backups.ok, backups.total, backups.corrupt, backups.noCRC,
                    fmtSize(totalBytes), elapsedMs);

        }, "intercooler-verify");

        verifyThread.setDaemon(true);
        verifyThread.start();
        return 1;
    }

    private static VerifyTally verifyBatch(CommandSourceStack source, List<Path> files, boolean deep, String kind) {
        VerifyTally tally = new VerifyTally();
        tally.total = files.size();
        long lastProgressLogNs = System.nanoTime();

        for (Path file : files) {
            LinearRegionFile.VerifyResult result = LinearRegionFile.verifyOnDisk(file, deep);
            if (result.compressedBytes > 0) {
                tally.bytesScanned += result.compressedBytes;
            }
            if (result.chunkCount > 0) {
                tally.chunksParsed += result.chunkCount;
            }
            if (result.ok) {
                tally.ok++;
                if (!result.hasCRC) tally.noCRC++;
            } else {
                tally.corrupt++;
                if (result.corruptChunkCount > 0) {
                    tally.corruptChunks += result.corruptChunkCount;
                }
                String reason = kind + ": " + file.getFileName() + " — " + result.reason;
                IntercoolerRuntime.LOGGER.warn("[Intercooler] CORRUPT: {}", reason);
                sendFromThread(source, "§c[Intercooler] CORRUPT: " + reason);
            }

            long nowNs = System.nanoTime();
            if (files.size() > 200 && nowNs - lastProgressLogNs > 10_000_000_000L) {
                lastProgressLogNs = nowNs;
                IntercoolerRuntime.LOGGER.info("[Intercooler] Verify progress ({}): {}/{} file(s) scanned.",
                        kind, tally.ok + tally.corrupt, tally.total);
            }
        }
        return tally;
    }

    private static final class VerifyTally {
        int total;
        int ok;
        int corrupt;
        int noCRC;
        int chunksParsed;
        int corruptChunks;
        long bytesScanned;
    }

    private static void sendFromThread(CommandSourceStack source, String msg) {
        source.sendSuccess(() -> Component.literal(msg), false);
    }

    // ---------------------------------------------------------------------------
    // /intercooler prune-chunks
    // ---------------------------------------------------------------------------

    private static int executePruneChunks(CommandContext<CommandSourceStack> ctx) {
        return ChunkPruner.startDryRun(ctx.getSource());
    }

    private static int executePruneChunksConfirm(CommandContext<CommandSourceStack> ctx) {
        return ChunkPruner.confirm(ctx.getSource());
    }

    // ---------------------------------------------------------------------------
    // /intercooler sync-backups
    // ---------------------------------------------------------------------------

    private static int executeSyncBackups(CommandContext<CommandSourceStack> ctx) {
        return BackupSyncer.startDryRun(ctx.getSource());
    }

    private static int executeSyncBackupsConfirm(CommandContext<CommandSourceStack> ctx) {
        return BackupSyncer.confirm(ctx.getSource());
    }

    // ---------------------------------------------------------------------------
    // /intercooler save-all
    // ---------------------------------------------------------------------------

    private static int executeSaveAll(CommandContext<CommandSourceStack> ctx) {
        return SaveAllRunner.start(ctx.getSource(), null);
    }

    private static int executeSaveAllWithLevel(CommandContext<CommandSourceStack> ctx) {
        int level = IntegerArgumentType.getInteger(ctx, "zstdLevel");
        return SaveAllRunner.start(ctx.getSource(), level);
    }

    // ---------------------------------------------------------------------------
    // /intercooler clear-cache
    // ---------------------------------------------------------------------------

    private static int executeClearCache(CommandContext<CommandSourceStack> ctx) {
        return ClearCacheRunner.start(ctx.getSource());
    }

    // ---------------------------------------------------------------------------
    // /intercooler bench [reset]
    // ---------------------------------------------------------------------------
    private static int executeBench(CommandContext<CommandSourceStack> ctx) {
        return executeBench(ctx, false);
    }

    private static int executeBenchDebug(CommandContext<CommandSourceStack> ctx) {
        return executeBench(ctx, true);
    }

    private static int executeBench(CommandContext<CommandSourceStack> ctx, boolean debug) {
        if (!IntercoolerStats.isEnabled()) {
            ctx.getSource().sendSuccess(() -> Component.literal(
                    "§e[Intercooler] Benchmark stats collection is currently disabled. "
                            + "Use §f/intercooler bench reset§e to enable it and start a fresh window."), false);
            return 1;
        }

        IntercoolerStats s = IntercoolerStats.INSTANCE;

        long cReads   = s.chunkReads.sum();
        long cWrites  = s.chunkWrites.sum();
        long rLoads   = s.regionLoads.sum();
        long rFlushes = s.regionFlushes.sum();
        long cHits    = s.cacheHits.sum();
        long cMisses  = s.cacheMisses.sum();
        long wHits    = s.wrapperCacheHits.sum();
        long wMisses  = s.wrapperCacheMisses.sum();
        long reloads  = s.residentReloads.sum();
        long evictions = s.residentEvictions.sum();
        long cTotal   = cHits + cMisses;
        long wTotal   = wHits + wMisses;
        long uncomp   = s.bytesUncompressed.sum();
        long comp     = s.bytesCompressed.sum();

        double uptime  = IntercoolerStats.uptimeSeconds();
        double hitPct  = cTotal == 0 ? 0.0 : cHits * 100.0 / cTotal;
        double wrapperHitPct = wTotal == 0 ? 0.0 : wHits * 100.0 / wTotal;
        double readTps = uptime > 0 ? cReads  / uptime : 0;
        double wrtTps  = uptime > 0 ? cWrites / uptime : 0;
        double loadReadAvgMs = IntercoolerStats.avgMs(s.regionLoadReadNs.sum(), rLoads);
        double loadVerifyAvgMs = IntercoolerStats.avgMs(s.regionLoadVerifyNs.sum(), rLoads);
        double loadDecompressAvgMs = IntercoolerStats.avgMs(s.regionLoadDecompressNs.sum(), rLoads);
        double loadParseAvgMs = IntercoolerStats.avgMs(s.regionLoadParseNs.sum(), rLoads);
        double flushSnapshotAvgMs = IntercoolerStats.avgMs(s.regionFlushSnapshotNs.sum(), rFlushes);
        double flushBuildAvgMs = IntercoolerStats.avgMs(s.regionFlushBuildNs.sum(), rFlushes);
        double flushCompressAvgMs = IntercoolerStats.avgMs(s.regionFlushCompressNs.sum(), rFlushes);
        double flushChecksumAvgMs = IntercoolerStats.avgMs(s.regionFlushChecksumNs.sum(), rFlushes);
        double flushWriteAvgMs = IntercoolerStats.avgMs(s.regionFlushWriteNs.sum(), rFlushes);
        double flushSyncAvgMs = IntercoolerStats.avgMs(s.regionFlushSyncNs.sum(), rFlushes);
        double flushRenameAvgMs = IntercoolerStats.avgMs(s.regionFlushRenameNs.sum(), rFlushes);

        String msg = "§6[Intercooler] Benchmark Report"
                + (debug ? " §8(debug)" : "")
                + "§8 (window: " + fmtUptime(uptime) + ")\n"
                + "§7§l  ── Chunk I/O ──§r\n"
                + "§7  Reads  : §f" + cReads
                + "§7  (" + String.format("%.1f", readTps) + "/s)"
                + "  avg §f" + String.format("%.3f", IntercoolerStats.avgMs(s.chunkReadNs.sum(), cReads))   + "ms"
                + "  min §f" + String.format("%.3f", IntercoolerStats.toMs(s.minChunkReadNs.get()))          + "ms"
                + "  max §f" + String.format("%.3f", IntercoolerStats.toMs(s.maxChunkReadNs.get()))          + "ms\n"
                + "§7  Deserialize: §f" + s.chunkDeserializes.sum()
                + "  avg §f" + String.format("%.3f", IntercoolerStats.avgMs(s.chunkDeserializeNs.sum(), s.chunkDeserializes.sum())) + "ms"
                + "  min §f" + String.format("%.3f", IntercoolerStats.toMs(s.minChunkDeserializeNs.get())) + "ms"
                + "  max §f" + String.format("%.3f", IntercoolerStats.toMs(s.maxChunkDeserializeNs.get())) + "ms\n"
                + "§7  Writes : §f" + cWrites
                + "§7  (" + String.format("%.1f", wrtTps) + "/s)"
                + "  avg §f" + String.format("%.3f", IntercoolerStats.avgMs(s.chunkWriteNs.sum(), cWrites)) + "ms"
                + "  min §f" + String.format("%.3f", IntercoolerStats.toMs(s.minChunkWriteNs.get()))         + "ms"
                + "  max §f" + String.format("%.3f", IntercoolerStats.toMs(s.maxChunkWriteNs.get()))         + "ms\n"
                + "§7§l  ── Region I/O ──§r\n"
                + "§7  Loads  : §f" + rLoads
                + "  avg §f" + String.format("%.1f", IntercoolerStats.avgMs(s.regionLoadNs.sum(), rLoads))   + "ms"
                + "  min §f" + String.format("%.1f", IntercoolerStats.toMs(s.minRegionLoadNs.get()))          + "ms"
                + "  max §f" + String.format("%.1f", IntercoolerStats.toMs(s.maxRegionLoadNs.get()))          + "ms\n"
                + (debug
                ? "§8    phases avg: read " + String.format("%.1f", loadReadAvgMs)
                + "  verify " + String.format("%.1f", loadVerifyAvgMs)
                + "  zstd " + String.format("%.1f", loadDecompressAvgMs)
                + "  parse " + String.format("%.1f", loadParseAvgMs) + " ms\n"
                : "")
                + "§7  Flushes: §f" + rFlushes
                + "  avg §f" + String.format("%.1f", IntercoolerStats.avgMs(s.regionFlushNs.sum(), rFlushes))+ "ms"
                + "  min §f" + String.format("%.1f", IntercoolerStats.toMs(s.minRegionFlushNs.get()))         + "ms"
                + "  max §f" + String.format("%.1f", IntercoolerStats.toMs(s.maxRegionFlushNs.get()))         + "ms\n"
                + (debug
                ? "§8    phases avg: snap " + String.format("%.1f", flushSnapshotAvgMs)
                + "  build " + String.format("%.1f", flushBuildAvgMs)
                + "  zstd " + String.format("%.1f", flushCompressAvgMs)
                + "  crc " + String.format("%.1f", flushChecksumAvgMs)
                + "  write " + String.format("%.1f", flushWriteAvgMs)
                + "  sync " + String.format("%.1f", flushSyncAvgMs)
                + "  rename " + String.format("%.1f", flushRenameAvgMs) + " ms\n"
                : "")
                + "§7§l  ── Compression ──§r\n"
                + "§7  Uncompressed: §f" + fmtSize(uncomp)
                + "  §7Compressed: §f" + fmtSize(comp)
                + "  §7Saved: §a" + String.format("%.1f%%", IntercoolerStats.compressionPct(uncomp, comp)) + "\n"
                + "§7§l  ── Region Cache ──§r\n"
                + "§7  Linear: §f" + cHits + "§7/§f" + cMisses
                + "  §7Rate: §f" + String.format("%.1f%%", hitPct) + "\n"
                + "§7  Wrapper: §f" + wHits + "§7/§f" + wMisses
                + "  §7Rate: §f" + String.format("%.1f%%", wrapperHitPct) + "\n"
                + "§7  Resident reloads: §f" + reloads
                + "  §7Evictions: §f" + evictions + "\n"
                + "§8  Tip: /intercooler bench debug for phase timings. "
                + "/intercooler bench reset to start a fresh window.";

        ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
        return 1;
    }

    private static int executeBenchReset(CommandContext<CommandSourceStack> ctx) {
        IntercoolerStats.enableAndReset();
        ctx.getSource().sendSuccess(() -> Component.literal(
                "§6[Intercooler] Benchmark stats reset. Window started now."), false);
        return 1;
    }

    // ---------------------------------------------------------------------------
    // /intercooler afk-compress
    // ---------------------------------------------------------------------------
    private static int executeAfkCompressStatus(CommandContext<CommandSourceStack> ctx) {
        String status;
        if (IdleRecompressor.isRunning()) {
            String mode = IdleRecompressor.isManual() ? "manual"
                    : IdleRecompressor.isBackground() ? "background, players online" : "auto";
            String radius = IdleRecompressor.keepHotRadius() >= 0
                    ? ", keeping " + IdleRecompressor.keepHotRadius() + " chunks around players hot" : "";
            int percent = IdleRecompressor.progressPercent();
            long leftMs = IdleRecompressor.remainingMs();
            String progress = percent < 0 ? "" : "Progress: §f" + percent + "%§a of " + IdleRecompressor.filesToDo()
                    + " files, " + IdleRecompressor.activeJobs() + " at once"
                    + (leftMs >= 0L ? ", about §f" + fmtDuration(leftMs) + "§a left. " : ". ");
            status = "§a[Intercooler] Recompression running (" + mode + radius + ", target: "
                    + IdleRecompressor.lastTargetDescription() + "). "
                    + progress
                    + "Scanned: §f" + IdleRecompressor.filesScanned()
                    + "§a  Upgraded: §f" + IdleRecompressor.filesRecompressed()
                    + "§a  Already optimal: §f" + IdleRecompressor.filesAlreadyOptimal()
                    + "§a  Skipped: §f" + IdleRecompressor.filesUnstableSkipped()
                    + "§a  Nothing to pack: §f" + IdleRecompressor.filesNothingToDo()
                    + "§a  Low-memory skips: §f" + IdleRecompressor.filesLowMemorySkipped()
                    + "§a  Chunks packed: §f" + IdleRecompressor.chunksPacked()
                    + "§a  Low-RAM pauses: §f" + IdleRecompressor.lowRamPauses()
                    + "§a  Saved: §f"    + fmtSize(IdleRecompressor.bytesSaved());
        } else {
            String autoStatus;
            if (!IdleRecompressor.isAutoEnabled()) {
                autoStatus = "§eauto disabled";
            } else {
                long idleRemainingMs = IdleRecompressor.idleRemainingMs();
                autoStatus = idleRemainingMs == 0L
                        ? "§aauto ready to start"
                        : "§7auto in §f" + fmtDuration(idleRemainingMs);
            }
            status = "§7[Intercooler] Recompression idle (" + autoStatus + "§7). "
                    + "§7Threshold: §f" + (IdleRecompressor.idleThresholdMs() / 60_000L) + "m"
                    + "§7  Min free RAM: §f" + IntercoolerConfig.getRecompressMinFreeRamPercent() + "%"
                    + "§7. "
                    + "Use '§fintercooler afk-compress start§7' to run manually.";
        }
        ctx.getSource().sendSuccess(() -> Component.literal(status), false);
        return 1;
    }

    private static String fmtDuration(long millis) {
        long totalSeconds = Math.max(0L, millis / 1000L);
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        if (hours > 0) return hours + "h " + minutes + "m";
        if (minutes > 0) return minutes + "m " + seconds + "s";
        return seconds + "s";
    }

    private static int executeAfkCompressStart(
            CommandContext<CommandSourceStack> ctx,
            CompressionAlgorithm.Algorithm algorithm,
            ServerLevel dimension) throws CommandSyntaxException {
        Path dimensionFilter = null;
        if (dimension != null) {
            Path regionFolder = IntercoolerRuntime.regionFolderForDimension(dimension.dimension());
            dimensionFilter = regionFolder != null ? regionFolder.getParent() : null;
        }
        if (!IdleRecompressor.startManual(algorithm, dimensionFilter)) {
            ctx.getSource().sendFailure(Component.literal("[Intercooler] Recompression is already running."));
            return 0;
        }
        String algoLabel = algorithm == CompressionAlgorithm.Algorithm.BROTLI ? "Brotli" : "Zstd";
        String dimensionArg = rawArgumentText(ctx, "dimension");
        String scopeLabel = dimensionArg != null ? (" (" + dimensionArg + " only)") : " (all dimensions)";
        ctx.getSource().sendSuccess(() -> Component.literal(
                "§a[Intercooler] Background recompression started (" + algoLabel + ")" + scopeLabel
                        + ". Progress: /intercooler afk-compress"), false);
        return 1;
    }

    /**
     * /intercooler cold [radius] [dimension]: packs every chunk more than {@code radius}
     * chunks from all online players into the cold tier. Chunks near a player stay hot.
     */
    private static int executeCold(CommandContext<CommandSourceStack> ctx, int radius,
                                   ServerLevel dimension) throws CommandSyntaxException {
        Path dimensionFilter = null;
        if (dimension != null) {
            Path regionFolder = IntercoolerRuntime.regionFolderForDimension(dimension.dimension());
            dimensionFilter = regionFolder != null ? regionFolder.getParent() : null;
        }
        CommandSourceStack source = ctx.getSource();
        MinecraftServer server = source.getServer();
        boolean started = IdleRecompressor.startColdPass(radius, dimensionFilter, summary -> server.execute(() -> {
            try {
                source.sendSuccess(() -> Component.literal("§a[Intercooler] Cold pass done: §f" + summary), true);
            } catch (RuntimeException ignored) {
                // The player who ran it may have left; the server log has the summary.
            }
        }));
        if (!started) {
            source.sendFailure(Component.literal("[Intercooler] A recompression is already running. "
                    + "Stop it with /intercooler cold stop, or wait for it to finish."));
            return 0;
        }
        String scope = dimension != null ? (" in " + rawArgumentText(ctx, "dimension")) : " in every dimension";
        source.sendSuccess(() -> Component.literal(
                "§a[Intercooler] Packing every chunk more than §f" + radius + "§a chunks from a player into the cold tier"
                        + scope + ". Chunks near players stay hot. This runs in the background and can take a while "
                        + "on a big world. Progress: §f/intercooler afk-compress§a, stop: §f/intercooler cold stop"), true);
        return 1;
    }

    private static int executeAfkCompressStop(CommandContext<CommandSourceStack> ctx) {
        if (!IdleRecompressor.isRunning()) {
            ctx.getSource().sendFailure(Component.literal("[Intercooler] Recompression is not running."));
            return 0;
        }
        IdleRecompressor.stopManual();
        ctx.getSource().sendSuccess(() -> Component.literal(
                "§e[Intercooler] Recompression stop requested."), false);
        return 1;
    }

    // ---------------------------------------------------------------------------
    // /intercooler pin / unpin / pins
    // ---------------------------------------------------------------------------
    private static Path resolveCurrentRegion(CommandContext<CommandSourceStack> ctx, int rx, int rz) {
        Path folder = IntercoolerRuntime.regionFolderForDimension(ctx.getSource().getLevel().dimension());
        if (folder == null) return null;
        return folder.resolve("r." + rx + "." + rz + ".linear");
    }

    private static int[] currentRegionCoords(CommandContext<CommandSourceStack> ctx) {
        Vec3 pos = ctx.getSource().getPosition();
        int rx = ((int) Math.floor(pos.x) >> 4) >> 5;
        int rz = ((int) Math.floor(pos.z) >> 4) >> 5;
        return new int[]{rx, rz};
    }

    private static int executePinHere(CommandContext<CommandSourceStack> ctx) {
        int[] rc = currentRegionCoords(ctx); return doPinRegion(ctx, rc[0], rc[1], true);
    }
    private static int executePinCoords(CommandContext<CommandSourceStack> ctx) {
        return doPinRegion(ctx, IntegerArgumentType.getInteger(ctx, "rx"),
                IntegerArgumentType.getInteger(ctx, "rz"), true);
    }
    private static int executeUnpinHere(CommandContext<CommandSourceStack> ctx) {
        int[] rc = currentRegionCoords(ctx); return doPinRegion(ctx, rc[0], rc[1], false);
    }
    private static int executeUnpinCoords(CommandContext<CommandSourceStack> ctx) {
        return doPinRegion(ctx, IntegerArgumentType.getInteger(ctx, "rx"),
                IntegerArgumentType.getInteger(ctx, "rz"), false);
    }

    private static int doPinRegion(CommandContext<CommandSourceStack> ctx, int rx, int rz, boolean pin) {
        Path regionFile = resolveCurrentRegion(ctx, rx, rz);
        if (regionFile == null) {
            ctx.getSource().sendFailure(Component.literal("[Intercooler] Could not resolve region folder."));
            return 0;
        }
        if (pin) {
            IntercoolerRuntime.pinRegion(regionFile);
            String msg = "§a[Intercooler] Pinned r." + rx + "." + rz + ".linear";
            ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
        } else {
            IntercoolerRuntime.unpinRegion(regionFile);
            String msg = "§e[Intercooler] Unpinned r." + rx + "." + rz + ".linear";
            ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
        }
        return 1;
    }

    private static int executeListPins(CommandContext<CommandSourceStack> ctx) {
        Set<Path> pins = IntercoolerRuntime.getPinnedPaths();
        if (pins.isEmpty()) {
            ctx.getSource().sendSuccess(() -> Component.literal("§7[Intercooler] No regions are pinned."), false);
            return 0;
        }
        StringBuilder sb = new StringBuilder("§6[Intercooler] Pinned regions (" + pins.size() + "):\n");
        pins.stream()
                .map(Path::getFileName).map(Path::toString).sorted()
                .forEach(name -> sb.append("§7  ").append(name).append('\n'));
        String msg = sb.toString().stripTrailing();
        ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
        return pins.size();
    }

    // ---------------------------------------------------------------------------
    // /intercooler export-mca
    // ---------------------------------------------------------------------------
    private static int executeExportStatus(CommandContext<CommandSourceStack> ctx) {
        if (!LinearExporter.isRunning()) {
            ctx.getSource().sendSuccess(() -> Component.literal(
                            "§7[Intercooler] No export running. Use '§fintercooler export-mca start§7' to begin.\n"
                                    + "§8Output: <worldname>_mca_export/ - .linear files are never modified.\n"
                                    + "§8Region files only (region, entities, poi). Copy level.dat, playerdata, data, datapacks, advancements and stats from your original world into the export folder yourself."),
                    false);
            return 0;
        }
        int done = LinearExporter.filesDone(), total = LinearExporter.filesTotal();
        int pct  = total == 0 ? 0 : done * 100 / total;
        final String statusMsg = "§a[Intercooler] Export running: §f" + done + "/" + total
                + " §a(" + pct + "%)"
                + (LinearExporter.filesFailed() > 0 ? "§c  " + LinearExporter.filesFailed() + " failed" : "");
        ctx.getSource().sendSuccess(() -> Component.literal(statusMsg), false);
        return 1;
    }

    private static int executeExportStart(CommandContext<CommandSourceStack> ctx) {
        if (LinearExporter.isRunning()) {
            ctx.getSource().sendFailure(Component.literal(
                    "[Intercooler] Export already running. Check /intercooler export-mca"));
            return 0;
        }
        Path worldRoot = IntercoolerRuntime.getWorldRoot();
        if (worldRoot == null) {
            ctx.getSource().sendFailure(Component.literal("[Intercooler] World root not set."));
            return 0;
        }
        ctx.getSource().getServer().saveAllChunks(false, true, false);
        if (!LinearExporter.start(worldRoot)) {
            ctx.getSource().sendFailure(Component.literal("[Intercooler] Could not start export."));
            return 0;
        }
        ctx.getSource().sendSuccess(() -> Component.literal(
                        "§a[Intercooler] Export started. Output: §f<worldname>_mca_export/\n"
                                + "§7Progress: §f/intercooler export-mca\n"
                                + "§8Region files only - copy level.dat, playerdata, data, datapacks, advancements and stats from your original world into the export folder yourself."),
                false);
        return 1;
    }

    private static int executeExportStop(CommandContext<CommandSourceStack> ctx) {
        if (!LinearExporter.isRunning()) {
            ctx.getSource().sendFailure(Component.literal("[Intercooler] No export running."));
            return 0;
        }
        LinearExporter.stop();
        ctx.getSource().sendSuccess(() -> Component.literal(
                "§e[Intercooler] Export stop requested. Already-exported files are kept."), false);
        return 1;
    }

    // -------------------------------------------------------------------------
    // /intercooler graph [stop | status | <stat> [stat2 ...] [duration:N|until-stopped] [interval:N] [single-graph]]
    // -------------------------------------------------------------------------

    /**
     * Parses and starts a new graph recording.
     *
     * <p>Positional argument order (space-separated, no key: prefixes):
     * <ol>
     *   <li><b>Duration</b> — a positive integer (seconds) or the literal
     *       {@code until-stopped} (records until {@code graph stop}).</li>
     *   <li><b>Interval</b> — a positive integer (seconds between samples).</li>
     *   <li><b>Mode</b> — {@code single-graph} or
     *       {@code multiple-graphs} (defaults to multiple-graphs).</li>
     *   <li><b>Stats</b> — one or more {@link GraphStat} keys.</li>
     * </ol>
     *
     * <p>Example: {@code /intercooler graph 300 10 single-graph chunk_read_avg_ms quietness_score}
     */
    private static int executeGraph(CommandContext<CommandSourceStack> ctx) {
        String rawArgs = StringArgumentType.getString(ctx, "args").trim();
        CommandSourceStack source = ctx.getSource();

        if (rawArgs.isEmpty()) {
            source.sendFailure(Component.literal(
                    "[Intercooler] Usage: /intercooler graph <duration|until-stopped> <interval> "
                            + "[single-graph|multiple-graphs] <stat> [stat2 ...]\n"
                            + "§7  Example: §f/intercooler graph 300 10 chunk_read_avg_ms quietness_score"));
            return 0;
        }

        String[] tokens = rawArgs.split("\\s+");
        int cursor = 0;

        // ── Token 1: duration ────────────────────────────────────────────────
        if (cursor >= tokens.length) {
            source.sendFailure(Component.literal(
                    "[Intercooler] Missing duration. Provide a number of seconds or 'until-stopped'."));
            return 0;
        }
        int durationSeconds;
        boolean untilStopped = tokens[cursor].equals("until-stopped");
        if (untilStopped) {
            durationSeconds = -1;
        } else {
            try {
                durationSeconds = Integer.parseInt(tokens[cursor]);
                if (durationSeconds <= 0) {
                    source.sendFailure(Component.literal(
                            "[Intercooler] Duration must be a positive number of seconds; got: "
                                    + tokens[cursor]));
                    return 0;
                }
            } catch (NumberFormatException e) {
                source.sendFailure(Component.literal(
                        "[Intercooler] Expected duration (number of seconds or 'until-stopped'), "
                                + "got: §f" + tokens[cursor]));
                return 0;
            }
        }
        cursor++;

        // ── Token 2: interval ────────────────────────────────────────────────
        if (cursor >= tokens.length) {
            source.sendFailure(Component.literal(
                    "[Intercooler] Missing interval. Provide a sample interval in seconds."));
            return 0;
        }
        int intervalSeconds;
        try {
            intervalSeconds = Integer.parseInt(tokens[cursor]);
            if (intervalSeconds <= 0) {
                source.sendFailure(Component.literal(
                        "[Intercooler] Interval must be a positive number of seconds; got: "
                                + tokens[cursor]));
                return 0;
            }
        } catch (NumberFormatException e) {
            source.sendFailure(Component.literal(
                    "[Intercooler] Expected interval (number of seconds), got: §f" + tokens[cursor]));
            return 0;
        }
        cursor++;

        // ── Token 3 (required): render mode ─────────────────────────────────
        if (cursor >= tokens.length) {
            source.sendFailure(Component.literal(
                    "[Intercooler] Missing render mode. Specify §fsingle-graph§c or §fmultiple-graphs§c."));
            return 0;
        }
        boolean singleGraph;
        if (tokens[cursor].equals("single-graph")) {
            singleGraph = true;
        } else if (tokens[cursor].equals("multiple-graphs")) {
            singleGraph = false;
        } else {
            source.sendFailure(Component.literal(
                    "[Intercooler] Expected 'single-graph' or 'multiple-graphs', got: §f"
                            + tokens[cursor]));
            return 0;
        }
        cursor++;

        // ── Remaining tokens: stat keys ──────────────────────────────────────
        if (cursor >= tokens.length) {
            source.sendFailure(Component.literal(
                    "[Intercooler] No stat keys provided. "
                            + "Example stats: §fchunk_read_avg_ms quietness_score pressure_score"));
            return 0;
        }
        Set<GraphStat> stats = new java.util.LinkedHashSet<>();
        List<String> unknownTokens = new ArrayList<>();
        while (cursor < tokens.length) {
            String token = tokens[cursor++];
            GraphStat stat = GraphStat.fromKey(token);
            if (stat != null) {
                stats.add(stat);
            } else {
                unknownTokens.add(token);
            }
        }
        if (!unknownTokens.isEmpty()) {
            source.sendFailure(Component.literal(
                    "[Intercooler] Unknown stat key(s): " + String.join(", ", unknownTokens)));
            return 0;
        }
        if (stats.isEmpty()) {
            source.sendFailure(Component.literal(
                    "[Intercooler] No valid stat keys found in the arguments."));
            return 0;
        }

        // ── Ensure IntercoolerStats is enabled ────────────────────────────────────
        if (!IntercoolerStats.isEnabled()) {
            IntercoolerStats.enableAndReset();
            source.sendSuccess(() -> Component.literal(
                    "§e[Intercooler] bench stats were not active — enabled and reset the "
                            + "measurement window now."), false);
        }

        // ── Start sampler ────────────────────────────────────────────────────
        Path worldRoot = IntercoolerRuntime.getWorldRoot();
        if (worldRoot == null) {
            source.sendFailure(Component.literal(
                    "[Intercooler] World root is not available — is the server fully started?"));
            return 0;
        }

        final int finalDuration = durationSeconds;
        final int finalInterval = intervalSeconds;
        final boolean finalSingle = singleGraph;
        final Set<GraphStat> finalStats = stats;

        boolean started = GraphSampler.start(
                finalStats, finalInterval, finalDuration, finalSingle, worldRoot,
                (outputPaths, error) -> {
                    if (error != null) {
                        source.sendSuccess(() -> Component.literal(
                                "§c[Intercooler] Graph recording failed: " + error), false);
                        return;
                    }
                    if (outputPaths.isEmpty()) {
                        source.sendSuccess(() -> Component.literal(
                                "§e[Intercooler] Graph recording finished but produced no data."), false);
                        return;
                    }
                    StringBuilder msg = new StringBuilder(
                            "§a[Intercooler] Graph recording complete — ")
                            .append(outputPaths.size()).append(" file(s):\n");
                    for (Path p : outputPaths) {
                        msg.append("§7  ").append(p.toAbsolutePath()).append('\n');
                    }
                    final String m = msg.toString().stripTrailing();
                    source.sendSuccess(() -> Component.literal(m), false);
                });

        if (!started) {
            source.sendFailure(Component.literal(
                    "[Intercooler] A graph recording is already running. "
                            + "Use §f/intercooler graph stop§c to stop it first."));
            return 0;
        }

        String statKeys = finalStats.stream().map(GraphStat::getKey)
                .collect(Collectors.joining(", "));
        String durationDesc = finalDuration < 0 ? "until stopped" : finalDuration + "s";
        source.sendSuccess(() -> Component.literal(
                "§6[Intercooler] Graph recording started.\n"
                        + "§7  Stats: §f" + statKeys + "\n"
                        + "§7  Interval: §f" + finalInterval + "s  "
                        + "§7Duration: §f" + durationDesc
                        + (finalSingle ? "  §7Mode: §fsingle SVG" : "  §7Mode: §fmultiple SVGs") + "\n"
                        + "§8  Warming up for " + GraphSampler.WARMUP_SECONDS + "s before first sample."), false);
        return 1;
    }

    private static int executeGraphStop(CommandContext<CommandSourceStack> ctx) {
        if (!GraphSampler.isRunning()) {
            ctx.getSource().sendFailure(Component.literal(
                    "[Intercooler] No graph recording is currently running."));
            return 0;
        }
        GraphSampler.stop();
        ctx.getSource().sendSuccess(() -> Component.literal(
                "§e[Intercooler] Graph stop requested — rendering collected samples now."), false);
        return 1;
    }

    private static int executeGraphStatus(CommandContext<CommandSourceStack> ctx) {
        if (!GraphSampler.isRunning()) {
            List<java.nio.file.Path> last = GraphSampler.getLastOutputPaths();
            String lastRun = last.isEmpty()
                    ? "§8(no completed recordings this session)"
                    : "§7  Last output: §f" + last.get(0).getParent();
            String lastErr = GraphSampler.lastError().isEmpty()
                    ? ""
                    : "\n§c  Last error: " + GraphSampler.lastError();
            ctx.getSource().sendSuccess(() -> Component.literal(
                    "§7[Intercooler] No graph recording is running.\n"
                            + lastRun + lastErr), false);
            return 0;
        }

        // Running — show warmup or recording state.
        if (GraphSampler.isWarmingUp()) {
            double warmupRemaining = GraphSampler.warmupRemainingSeconds();
            ctx.getSource().sendSuccess(() -> Component.literal(
                    "§e[Intercooler] Graph recording: warming up — "
                            + String.format("%.0fs", warmupRemaining)
                            + "s until first sample.\n"
                            + "§7  Stats: §f"
                            + GraphSampler.getActiveStats().stream()
                            .map(GraphStat::getKey)
                            .collect(Collectors.joining(", "))), false);
            return 1;
        }

        Set<GraphStat> active = GraphSampler.getActiveStats();
        int collected = GraphSampler.samplesCollected();
        double elapsed = GraphSampler.elapsedSeconds();
        int duration = GraphSampler.getDurationSeconds();
        int interval = GraphSampler.getIntervalSeconds();

        String remainingStr = duration < 0
                ? "until-stopped"
                : String.format("%.0fs remaining", Math.max(0, duration - elapsed));

        String statKeys = active.stream()
                .map(GraphStat::getKey)
                .collect(Collectors.joining(", "));

        ctx.getSource().sendSuccess(() -> Component.literal(
                "§6[Intercooler] Graph recording in progress.\n"
                        + "§7  Stats: §f" + statKeys + "\n"
                        + "§7  Samples: §f" + collected
                        + "  §7Elapsed: §f" + String.format("%.0fs", elapsed)
                        + "  §7Interval: §f" + interval + "s\n"
                        + "§7  " + remainingStr), false);
        return 1;
    }

    /**
     * Suggestion provider for the greedy {@code args} argument.
     *
     * Positional slot awareness:
     * <ul>
     *   <li>Slot 0 — duration: suggests common durations and {@code until-stopped}.</li>
     *   <li>Slot 1 — interval: suggests common intervals.</li>
     *   <li>Slot 2 — render mode: suggests {@code single-graph} and
     *       {@code multiple-graphs} exclusively (no stat keys).</li>
     *   <li>Slot 3+ — stat keys: suggests remaining {@link GraphStat} keys,
     *       filtering out ones already typed.</li>
     * </ul>
     */
    private static CompletableFuture<Suggestions> suggestGraphArgs(
            CommandContext<CommandSourceStack> ctx, SuggestionsBuilder builder) {

        String remaining = builder.getRemaining();
        String[] parts = remaining.split(" ", -1);
        int committed = parts.length - 1;
        String current = parts[parts.length - 1];

        int currentTokenStart = builder.getStart() + remaining.length() - current.length();
        SuggestionsBuilder sub = builder.createOffset(currentTokenStart);

        // Determine how many positional slots have been filled.
        boolean hasDuration = committed >= 1;
        boolean hasInterval = committed >= 2;
        boolean hasMode     = committed >= 3;
        // Stat keys start at committed token index 3.
        Set<String> usedStatKeys = new java.util.HashSet<>();
        for (int i = 3; i < committed; i++) {
            usedStatKeys.add(parts[i]);
        }

        if (!hasDuration) {
            // Slot 0: duration.
            Stream.of("30", "60", "120", "300", "600", "until-stopped")
                    .filter(s -> s.startsWith(current))
                    .forEach(sub::suggest);
            return sub.buildFuture();
        }

        if (!hasInterval) {
            // Slot 1: interval.
            Stream.of("1", "5", "10", "30", "60")
                    .filter(s -> s.startsWith(current))
                    .forEach(sub::suggest);
            return sub.buildFuture();
        }

        if (!hasMode) {
            // Slot 2: render mode only — no stat keys yet.
            Stream.of("single-graph", "multiple-graphs")
                    .filter(s -> s.startsWith(current))
                    .forEach(sub::suggest);
            return sub.buildFuture();
        }

        // Slot 3+: stat keys only.
        for (GraphStat stat : GraphStat.values()) {
            String key = stat.getKey();
            if (!usedStatKeys.contains(key) && key.startsWith(current)) {
                sub.suggest(key, net.minecraft.network.chat.Component.literal(stat.getLabel()));
            }
        }
        return sub.buildFuture();
    }

    // ---------------------------------------------------------------------------
    // Shared formatting helpers
    // ---------------------------------------------------------------------------
    private static String fmtSize(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L)
            return String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        if (bytes >= 1024L * 1024L)
            return String.format("%.2f MB", bytes / (1024.0 * 1024.0));
        return String.format("%.2f KB", bytes / 1024.0);
    }

    private static String fmtPercent(double value) {
        return String.format("%.0f%%", Math.max(0.0D, value) * 100.0D);
    }

    private static String fmtScore(double value) {
        return String.format("%.2f", Math.max(0.0D, value));
    }

    private static String fmtSince(long timestampMs) {
        if (timestampMs <= 0L) {
            return "never";
        }
        return fmtDuration(Math.max(0L, System.currentTimeMillis() - timestampMs)) + " ago";
    }

    private static String fmtUptime(double s) {
        if (s < 60)   return String.format("%.0fs", s);
        if (s < 3600) return String.format("%.0fm %.0fs", s / 60, s % 60);
        return String.format("%.0fh %.0fm", s / 3600, (s % 3600) / 60);
    }
}
