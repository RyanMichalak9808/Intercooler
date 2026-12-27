package com.ryanmichalak.intercooler.mc263;

import com.ryanmichalak.intercooler.minecraftapi.WorldPathResolver;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Path;

public final class Minecraft263WorldPathResolver implements WorldPathResolver {

    public static final Minecraft263WorldPathResolver INSTANCE =
            new Minecraft263WorldPathResolver();

    private Minecraft263WorldPathResolver() {}

    @Override
    public Path resolveWorldRoot(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }

    @Override
    public Path resolveRegionFolder(Path worldRoot, ResourceKey<Level> dimension) {
        // Since 26.1 every dimension, the overworld included, lives in dimensions/<namespace>/<path>.
        return DimensionType.getStorageFolder(dimension, worldRoot).resolve("region");
    }
}
