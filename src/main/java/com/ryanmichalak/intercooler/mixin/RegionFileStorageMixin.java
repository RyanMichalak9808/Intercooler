package com.ryanmichalak.intercooler.mixin;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import com.ryanmichalak.intercooler.IntercoolerStats;
import com.ryanmichalak.intercooler.linear.DHPregenMonitor;
import com.ryanmichalak.intercooler.linear.IdleRecompressor;
import com.ryanmichalak.intercooler.linear.LinearBackedRegionFile;
import com.ryanmichalak.intercooler.linear.LinearRegionFile;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Group;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Mixin(RegionFileStorage.class)
public abstract class RegionFileStorageMixin {

    @Shadow @Final
    Path folder;

    @Shadow @Final
    private boolean sync;

    @Shadow @Final
    private Long2ObjectLinkedOpenHashMap<RegionFile> regionCache;

    @Unique
    private Long2ObjectLinkedOpenHashMap<LinearRegionFile> linearCache;

    @Unique
    private void ensureLinearCacheInitialized() {
        if (linearCache != null) {
            return;
        }
        synchronized (this) {
            if (linearCache == null) {
                linearCache = new Long2ObjectLinkedOpenHashMap<>();
                IntercoolerRuntime.onRegionStorageOpened(folder);
                IntercoolerRuntime.registerStorageCache(this::evictAllCached);
            }
        }
    }

    @Unique
    private synchronized LinearRegionFile linearGetOrCreate(ChunkPos pos, boolean existingOnly) throws IOException {
        ensureLinearCacheInitialized();
        if (folder == null) return null;

        // 26.1+: ChunkPos.asLong is gone; use ChunkPos.pack instead
        long key = ChunkPos.pack(pos.getRegionX(), pos.getRegionZ());

        LinearRegionFile cached = linearCache.getAndMoveToFirst(key);
        if (cached != null) {
            IntercoolerStats.recordCacheHit();
            return cached;
        }
        IntercoolerStats.recordCacheMiss();

        if (linearCache.size() >= DHPregenMonitor.effectiveCacheSize()) {
            long evictKey = IntercoolerRuntime.chooseEvictionKey(folder, linearCache);
            if (evictKey != Long.MIN_VALUE) {
                LinearRegionFile evicted = linearCache.remove(evictKey);
                RegionFile staleWrapper = regionCache.remove(evictKey);
                if (staleWrapper != null) {
                    staleWrapper.close();
                }
                IntercoolerRuntime.submitFlush(evicted);
            } else {
                // Cache is full and every entry is dirty/flushing right now - nothing
                // can be safely evicted. Priority-flush the worst offender instead of
                // silently growing past the configured cap.
                IntercoolerRuntime.maybePanicFlush(linearCache.values());
            }
        }

        Path linearPath = IntercoolerRuntime.resolveLinearRegionPath(folder, pos);
        IntercoolerRuntime.convertLegacyRegionIfNeeded(folder, pos);
        LinearRegionFile region = new LinearRegionFile(linearPath, sync);
        linearCache.putAndMoveToFirst(key, region);
        return region;
    }


    @Unique
    private int evictAllCached() {
        List<Long> keys;
        synchronized (this) {
            keys = new ArrayList<>(linearCache.keySet());
        }

        int evicted = 0;
        for (long key : keys) {
            LinearRegionFile region;
            synchronized (this) {
                region = linearCache.get(key);
                if (region == null
                        || !region.canEvictFromCache()
                        || IntercoolerRuntime.isPinnedNormalized(region.getNormalizedPath())) {
                    continue;
                }
                linearCache.remove(key);
                RegionFile staleWrapper = regionCache.remove(key);
                if (staleWrapper != null) {
                    try {
                        staleWrapper.close();
                    } catch (IOException ignored) {}
                }
            }
            IntercoolerRuntime.submitFlush(region);
            evicted++;
        }
        return evicted;
    }

    /**
     * Replaces Anvil (.mca) chunk reading with Linear (.linear) format.
     * Uses a cancellable HEAD inject instead of @Overwrite so other mods can
     * still inject into vanilla's read(ChunkPos) body without a Mixin conflict.
     */
    @Inject(
            method = "read(Lnet/minecraft/world/level/ChunkPos;)Lnet/minecraft/nbt/CompoundTag;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void interceptLinearRead(ChunkPos pos, CallbackInfoReturnable<CompoundTag> cir) throws IOException {
        IdleRecompressor.notifyIO();
        LinearRegionFile region = linearGetOrCreate(pos, true);
        if (region == null) {
            cir.setReturnValue(null);
            return;
        }
        try (DataInputStream dis = region.read(pos)) {
            if (dis == null) {
                cir.setReturnValue(null);
                return;
            }
            boolean statsEnabled = IntercoolerStats.isEnabled();
            long t = statsEnabled ? System.nanoTime() : 0L;
            CompoundTag tag = NbtIo.read(dis);
            if (statsEnabled) {
                IntercoolerStats.recordChunkDeserialize(System.nanoTime() - t);
            }
            cir.setReturnValue(tag);
        } catch (IOException e) {
            IntercoolerRuntime.LOGGER.error("[Intercooler] Failed to read chunk {}: {}",
                    pos, e.getMessage(), e);
            throw e;
        }
    }

    /**
     * @author Intercooler
     * @reason Replace Anvil (.mca) chunk writing with Linear (.linear) format.
     */
    @Overwrite
    public void write(ChunkPos pos, CompoundTag tag) throws IOException {
        IdleRecompressor.notifyIO();
        if (tag == null) return;
        LinearRegionFile region = linearGetOrCreate(pos, false);
        if (region == null)
            throw new IOException("[Intercooler] Could not open region for " + pos);
        try (DataOutputStream dos = region.write(pos)) {
            boolean statsEnabled = IntercoolerStats.isEnabled();
            long t = statsEnabled ? System.nanoTime() : 0L;
            NbtIo.write(tag, dos);
            if (statsEnabled) {
                IntercoolerStats.recordChunkWrite(System.nanoTime() - t);
            }
        } catch (IOException e) {
            IntercoolerRuntime.LOGGER.error("[Intercooler] Failed to write chunk {}: {}",
                    pos, e.getMessage(), e);
            throw e;
        }
    }

    /**
     * Returns a LinearBackedRegionFile for c2me's direct RegionFile access path. The vanilla method is
     * getRegionFile(ChunkPos) up to 26.2 and getRegionFile(ChunkPos, boolean create) from 26.3 on, so exactly one
     * of these two injectors finds its target. Intercooler always resolves/creates its own storage, whatever the
     * flag says.
     */
    @Group(name = "getRegionFile", min = 1, max = 1)
    @Inject(
            method = "getRegionFile(Lnet/minecraft/world/level/ChunkPos;Z)Lnet/minecraft/world/level/chunk/storage/RegionFile;",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void replaceRegionFile(ChunkPos pos, boolean create, CallbackInfoReturnable<RegionFile> cir) throws IOException {
        cir.setReturnValue(backedRegionFile(pos));
    }

    @Group(name = "getRegionFile", min = 1, max = 1)
    @Inject(
            method = "getRegionFile(Lnet/minecraft/world/level/ChunkPos;)Lnet/minecraft/world/level/chunk/storage/RegionFile;",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void replaceRegionFileUpTo262(ChunkPos pos, CallbackInfoReturnable<RegionFile> cir) throws IOException {
        cir.setReturnValue(backedRegionFile(pos));
    }

    @Unique
    private synchronized RegionFile backedRegionFile(ChunkPos pos) throws IOException {
        ensureLinearCacheInitialized();
        long key = ChunkPos.pack(pos.getRegionX(), pos.getRegionZ());

        RegionFile cached = regionCache.getAndMoveToFirst(key);
        if (cached != null) {
            IntercoolerStats.recordWrapperCacheHit();
            if (cached instanceof LinearBackedRegionFile) {
                linearCache.getAndMoveToFirst(key);
            }
            return cached;
        }
        IntercoolerStats.recordWrapperCacheMiss();

        if (regionCache.size() >= DHPregenMonitor.effectiveCacheSize()) {
            regionCache.removeLast().close();
        }

        LinearRegionFile linear = linearGetOrCreate(pos, false);
        LinearBackedRegionFile backed = LinearBackedRegionFile.create(linear);
        regionCache.putAndMoveToFirst(key, backed);
        return backed;
    }

    /**
     * @author Intercooler
     * @reason Flush Linear region files.
     */
    @Overwrite
    public void flush() throws IOException {
        ensureLinearCacheInitialized();
        final List<LinearRegionFile> toFlush;
        synchronized (this) {
            toFlush = new ArrayList<>();
            for (LinearRegionFile region : linearCache.values()) {
                if (region.isDirty()) {
                    toFlush.add(region);
                }
            }
        }
        try {
            IntercoolerRuntime.flushRegionsBlocking(toFlush);
        } catch (IOException e) {
            IntercoolerRuntime.LOGGER.error("[Intercooler] Flush error: {}", e.getMessage(), e);
            throw e;
        }
    }

    /**
     * @author Intercooler
     * @reason Close Linear region files.
     */
    @Overwrite
    public void close() throws IOException {
        ensureLinearCacheInitialized();
        final List<LinearRegionFile> toClose;
        synchronized (this) {
            toClose = new ArrayList<>(linearCache.values());
            linearCache.clear();
            regionCache.clear();
        }
        try {
            IntercoolerRuntime.closeRegionsBlocking(toClose);
        } catch (IOException e) {
            IntercoolerRuntime.LOGGER.error("[Intercooler] Close error: {}", e.getMessage(), e);
            throw e;
        }
    }

    /**
     * @author Intercooler
     * @reason Replace Anvil scanChunk with the Linear format scan path.
     */
    @Overwrite
    public void scanChunk(ChunkPos pos, StreamTagVisitor visitor) throws IOException {
        ensureLinearCacheInitialized();
        IdleRecompressor.notifyIO();
        LinearRegionFile region = linearGetOrCreate(pos, true);
        if (region == null) return;
        try (DataInputStream dis = region.read(pos)) {
            if (dis != null) NbtIo.parse(dis, visitor, NbtAccounter.unlimitedHeap());
        } catch (IOException e) {
            IntercoolerRuntime.LOGGER.error("[Intercooler] Failed to scan chunk {}: {}",
                    pos, e.getMessage(), e);
            throw e;
        }
    }
}