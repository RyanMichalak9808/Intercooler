package com.ryanmichalak.intercooler.fabricfamily;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import com.ryanmichalak.intercooler.command.IntercoolerCommand;
import com.ryanmichalak.intercooler.config.FabricConfigIO;
import com.ryanmichalak.intercooler.config.FabricIntercoolerConfig;
import com.ryanmichalak.intercooler.config.IntercoolerConfig;
import com.ryanmichalak.intercooler.loaderfamilies.LoaderBootstrap;
import com.ryanmichalak.intercooler.minecraftapi.MinecraftFamily;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

public final class Fabric119To12111Bootstrap implements LoaderBootstrap {

    private final MinecraftFamily minecraftFamily;
    private final IntercoolerRuntime runtime;

    public Fabric119To12111Bootstrap(MinecraftFamily minecraftFamily) {
        this.minecraftFamily = minecraftFamily;
        this.runtime = installRuntime();
    }

    private IntercoolerRuntime installRuntime() {
        return LoaderBootstrap.super.installRuntime(minecraftFamily);
    }

    public void onInitialize() {
        pushConfig();

        ServerLifecycleEvents.SERVER_STARTING.register(runtime::onServerStarting);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> runtime.onServerStopping());
        ServerTickEvents.END_SERVER_TICK.register(server -> runtime.onServerTick());

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                IntercoolerCommand.register(dispatcher));
    }

    private void pushConfig() {
        FabricIntercoolerConfig cfg = FabricConfigIO.load();
        IntercoolerConfig.update(
                cfg.compressionLevel,
                cfg.regionCacheSize,
                cfg.backupEnabled,
                cfg.backupMinChangedChunks,
                cfg.backupMinChangedKb,
                cfg.backupMaxAgeMinutes,
                cfg.backupQuietSeconds,
                cfg.regionsPerSaveTick,
                cfg.confirmWindowSeconds,
                cfg.pressureFlushMinDirtyRegions,
                cfg.pressureFlushMaxDirtyRegions,
                cfg.slowIoThresholdMs,
                cfg.diskSpaceWarnGb,
                cfg.autoRecompressEnabled,
                cfg.idleThresholdMinutes,
                cfg.recompressMinFreeRamPercent,
                cfg.bulkConvertOnLoad,
                cfg.pruneMaxInhabitedTimeTicks,
                cfg.pruneMinRegionQuietHours,
                cfg.idleRecompressAlgorithm,
                cfg.backupCompressionAlgorithm
        );
        IntercoolerConfig.setBackupOnConvert(cfg.backupOnConvert);
        IntercoolerConfig.setTiering(cfg.hotDictionary, cfg.coldCompressionLevel, cfg.coldStripLight, cfg.coldThreads);
        IntercoolerConfig.setColdFullSpeedThreads(cfg.coldFullSpeedThreads);
        IntercoolerConfig.setColdLimits(cfg.coldWindowLog, cfg.coldSegmentMaxMB);
        IntercoolerConfig.setColdWhilePlaying(cfg.coldWhilePlaying, cfg.coldKeepHotRadius, cfg.coldRegionQuietMinutes);
    }
}
