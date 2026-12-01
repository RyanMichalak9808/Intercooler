package com.ryanmichalak.intercooler.mc263;

import com.ryanmichalak.intercooler.linear.IdleRecompressor;
import com.ryanmichalak.intercooler.linear.MCAConverter;
import com.ryanmichalak.intercooler.minecraftapi.RegionStorageHooks;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

import java.io.IOException;
import java.nio.file.Path;

public final class Minecraft263RegionStorageHooks implements RegionStorageHooks {

    public static final Minecraft263RegionStorageHooks INSTANCE =
            new Minecraft263RegionStorageHooks();

    private Minecraft263RegionStorageHooks() {}

    @Override
    public void onStorageOpened(Path regionFolder) {
        if (regionFolder == null) return;
        MCAConverter.convertFolder(regionFolder);
        IdleRecompressor.registerFolder(regionFolder);
    }

    @Override
    public Path resolveLinearRegionPath(Path regionFolder, ChunkPos chunkPos) {
        return regionFolder.resolve(
                "r." + chunkPos.getRegionX() + "." + chunkPos.getRegionZ() + ".linear");
    }

    @Override
    public RegionFile openVanillaRegionFile(Path regionFilePath, Path regionFolder, boolean sync) throws IOException {
        return new RegionFile(
                new RegionStorageInfo("intercooler", Level.OVERWORLD, "region"),
                regionFilePath,
                regionFolder,
                sync
        );
    }
}
