package com.ryanmichalak.intercooler;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.nio.file.Path;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Once-per-second snapshot of which regions are "near" a player, per dimension.
 *
 * Built on the server thread, read lock-free from chunk I/O threads. The snapshot
 * is immutable after publication (volatile swap), so readers never see a set being
 * mutated. Keyed by dimension root (the parent of the region/poi/entities folder),
 * the same key IdleRecompressor's dimension filter already uses.
 */
public final class PlayerProximity {

    /** Chebyshev distance in regions. 1 covers a 32-chunk view distance from any position. */
    static final int NEAR_RADIUS_REGIONS = 1;

    /** Multiplier on resident-trim priority for regions near a player (lower = kept longer). */
    static final double NEAR_TRIM_FACTOR = 0.25D;

    private static volatile Map<Path, LongOpenHashSet> nearByDimension = Map.of();
    /** Online players' chunk positions per dimension root, as packed (x, z) longs. */
    private static volatile Map<Path, long[]> playerChunksByDimension = Map.of();

    private PlayerProximity() {}

    /** Call from the server thread (IntercoolerRuntime.onServerTick, ~1/s). */
    public static void refresh(MinecraftServer server) {
        if (server == null) {
            clear();
            return;
        }
        try {
            Map<Path, LongOpenHashSet> next = new HashMap<>();
            Map<Path, long[]> chunks = new HashMap<>();
            for (ServerLevel level : server.getAllLevels()) {
                List<ServerPlayer> players = level.players();
                if (players.isEmpty()) continue;
                Path regionFolder = IntercoolerRuntime.regionFolderForDimension(level.dimension());
                Path dimensionRoot = regionFolder == null ? null : regionFolder.getParent();
                if (dimensionRoot == null) continue;
                Path key = dimensionRoot.toAbsolutePath().normalize();
                long[] pc = new long[players.size()];
                int n = 0;
                for (ServerPlayer player : players) {
                    int bx = (int) Math.floor(player.getX());
                    int bz = (int) Math.floor(player.getZ());
                    addPlayer(next, key, bx >> 9, bz >> 9);
                    pc[n++] = pack(bx >> 4, bz >> 4);
                }
                long[] prev = chunks.get(key);
                if (prev != null) {
                    long[] merged = java.util.Arrays.copyOf(prev, prev.length + n);
                    System.arraycopy(pc, 0, merged, prev.length, n);
                    pc = merged;
                }
                chunks.put(key, pc);
            }
            nearByDimension = next;
            playerChunksByDimension = chunks;
        } catch (RuntimeException e) {
            // Never let a proximity hiccup break the tick; fall back to plain LRU behavior.
            nearByDimension = Map.of();
            playerChunksByDimension = Map.of();
            IntercoolerRuntime.LOGGER.debug("[Intercooler] PlayerProximity refresh failed: {}", e.getMessage());
        }
    }

    public static void clear() {
        nearByDimension = Map.of();
        playerChunksByDimension = Map.of();
    }

    /** True if any player is online in any dimension (as of the last refresh). */
    public static boolean anyPlayerOnline() {
        for (long[] pc : playerChunksByDimension.values()) if (pc.length > 0) return true;
        return false;
    }

    /**
     * Chunks of region (regionX, regionZ) that lie within {@code radius} chunks
     * (square distance, like view distance) of an online player in that dimension,
     * as region-local indices (x + z * 32). Null when no chunk of the region is near
     * a player or {@code radius} is negative.
     */
    public static BitSet keepHotMask(Path dimensionRoot, int regionX, int regionZ, int radius) {
        if (dimensionRoot == null || radius < 0) return null;
        long[] pc = playerChunksByDimension.get(dimensionRoot.toAbsolutePath().normalize());
        return keepHotMask(pc, regionX, regionZ, radius);
    }

    static BitSet keepHotMask(long[] playerChunks, int regionX, int regionZ, int radius) {
        if (playerChunks == null || playerChunks.length == 0 || radius < 0) return null;
        BitSet mask = null;
        int baseX = regionX << 5, baseZ = regionZ << 5;
        for (long p : playerChunks) {
            int px = (int) p, pz = (int) (p >> 32);
            int x0 = Math.max(baseX, px - radius), x1 = Math.min(baseX + 31, px + radius);
            int z0 = Math.max(baseZ, pz - radius), z1 = Math.min(baseZ + 31, pz + radius);
            if (x0 > x1 || z0 > z1) continue;
            if (mask == null) mask = new BitSet(1024);
            for (int z = z0; z <= z1; z++) {
                mask.set((x0 - baseX) + (z - baseZ) * 32, (x1 - baseX) + (z - baseZ) * 32 + 1);
            }
        }
        return mask;
    }

    /** Test hook: replaces the player chunk snapshot for one dimension. */
    static void setPlayerChunksForTests(Path dimensionRoot, long... packedChunks) {
        Map<Path, long[]> copy = new HashMap<>(playerChunksByDimension);
        copy.put(dimensionRoot.toAbsolutePath().normalize(), packedChunks);
        playerChunksByDimension = copy;
    }

    public static long packChunk(int chunkX, int chunkZ) {
        return pack(chunkX, chunkZ);
    }

    public static boolean isNear(Path dimensionRoot, int regionX, int regionZ) {
        if (dimensionRoot == null) return false;
        LongOpenHashSet near = nearByDimension.get(dimensionRoot);
        return near != null && near.contains(pack(regionX, regionZ));
    }

    public static double trimFactor(Path dimensionRoot, int regionX, int regionZ) {
        return isNear(dimensionRoot, regionX, regionZ) ? NEAR_TRIM_FACTOR : 1.0D;
    }

    static void addPlayer(Map<Path, LongOpenHashSet> map, Path dimensionRoot, int regionX, int regionZ) {
        LongOpenHashSet set = map.computeIfAbsent(dimensionRoot, k -> new LongOpenHashSet());
        for (int dx = -NEAR_RADIUS_REGIONS; dx <= NEAR_RADIUS_REGIONS; dx++) {
            for (int dz = -NEAR_RADIUS_REGIONS; dz <= NEAR_RADIUS_REGIONS; dz++) {
                set.add(pack(regionX + dx, regionZ + dz));
            }
        }
    }

    /** Test hook: adds a player at the given region to the current snapshot. */
    static void setPlayerForTests(Path dimensionRoot, int regionX, int regionZ) {
        Map<Path, LongOpenHashSet> copy = new HashMap<>();
        for (Map.Entry<Path, LongOpenHashSet> e : nearByDimension.entrySet()) {
            copy.put(e.getKey(), new LongOpenHashSet(e.getValue()));
        }
        addPlayer(copy, dimensionRoot, regionX, regionZ);
        nearByDimension = copy;
    }

    private static long pack(int x, int z) {
        return ((long) x & 0xFFFFFFFFL) | ((long) z << 32);
    }
}