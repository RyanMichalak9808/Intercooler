package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.LinearTestSupport;
import com.ryanmichalak.intercooler.PlayerProximityTestHooks;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 1.0.4: /intercooler cold keeps chunks near players hot and packs the rest. */
class ColdKeepHotTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() { LinearTestSupport.resetState(); }

    @AfterEach
    void tearDown() { LinearTestSupport.resetState(); }

    private static CompoundTag chunk(int x, int z, int version) {
        CompoundTag tag = LinearTestData.simpleChunk("v" + version, x, z);
        tag.putInt("ic_version", version);
        tag.putLongArray("payload", new long[]{x, z, version, 42L * version});
        return tag;
    }

    private Map<ChunkPos, CompoundTag> writeFullRegion(Path file) throws IOException {
        Map<ChunkPos, CompoundTag> chunks = new HashMap<>();
        for (int z = 0; z < 32; z++) for (int x = 0; x < 32; x++) chunks.put(new ChunkPos(x, z), chunk(x, z, 1));
        LinearTestData.writeRegion(file, chunks);
        return chunks;
    }

    private static void assertAllChunks(Path file, Map<ChunkPos, CompoundTag> chunks) throws IOException {
        LinearRegionFile check = new LinearRegionFile(file, false);
        try {
            for (Map.Entry<ChunkPos, CompoundTag> e : chunks.entrySet()) {
                try (DataInputStream in = check.read(e.getKey())) {
                    assertNotNull(in, "missing " + e.getKey());
                    assertEquals(e.getValue(), NbtIo.read(in), "chunk " + e.getKey());
                }
            }
        } finally {
            LinearRegionFile.ALL_OPEN.remove(check);
            check.releaseChunkData();
        }
    }

    @Test
    void keepHotMaskCoversASquareAroundThePlayerClippedToTheRegion() {
        long[] player = {com.ryanmichalak.intercooler.PlayerProximity.packChunk(5, 5)};
        BitSet m = PlayerProximityTestHooks.mask(player, 0, 0, 2);
        assertEquals(25, m.cardinality());
        assertTrue(m.get(3 + 3 * 32));
        assertTrue(m.get(7 + 7 * 32));
        assertFalse(m.get(8 + 5 * 32));
        // Player in region (-1,-1) near the corner reaches into region (0,0).
        long[] corner = {com.ryanmichalak.intercooler.PlayerProximity.packChunk(-1, -1)};
        BitSet c = PlayerProximityTestHooks.mask(corner, 0, 0, 3);
        assertEquals(9, c.cardinality());
        assertNull(PlayerProximityTestHooks.mask(corner, 5, 5, 20));
        assertNull(PlayerProximityTestHooks.mask(player, 0, 0, -1));
    }

    @Test
    void partialPackKeepsNearChunksAsFramesAndRoundTrips() throws Exception {
        Path file = tempDir.resolve("region/r.0.0.linear");
        Map<ChunkPos, CompoundTag> chunks = writeFullRegion(file);
        long before = java.nio.file.Files.size(file);

        BitSet keepHot = PlayerProximityTestHooks.mask(
                new long[]{com.ryanmichalak.intercooler.PlayerProximity.packChunk(10, 10)}, 0, 0, 4);
        assertEquals(81, keepHot.cardinality());
        IdleRecompressor.RecompressResult r = IdleRecompressor.recompressToCold(file, 12, keepHot);
        assertEquals(IdleRecompressor.RecompressOutcome.UPGRADED, r.outcome());

        RegionTierScanner.ChunkTable t = RegionTierScanner.chunkTable(file);
        assertEquals(keepHot, t.hot(), "exactly the chunks near the player stay hot");
        assertEquals(1024, t.present().cardinality());
        assertEquals(IcRegionCodec.TIER_HOT, t.tier());
        assertTrue(java.nio.file.Files.size(file) < before);
        assertTrue(LinearRegionFile.verifyOnDisk(file, true).ok);
        assertAllChunks(file, chunks);

        // Same player position: nothing left to do. Player gone: the rest still needs packing.
        int target = CompressionAlgorithm.encodeZstd(12) & 0xFF;
        assertFalse(IdleRecompressor.needsColdWork(file, keepHot, target));
        assertTrue(IdleRecompressor.needsColdWork(file, null, target));

        // Player left: a full pass makes it entirely cold.
        assertEquals(IdleRecompressor.RecompressOutcome.UPGRADED,
                IdleRecompressor.recompressToCold(file, 12, null).outcome());
        RegionTierScanner.ChunkTable cold = RegionTierScanner.chunkTable(file);
        assertTrue(cold.hot().isEmpty());
        assertEquals(IcRegionCodec.TIER_COLD, cold.tier());
        assertFalse(IdleRecompressor.needsColdWork(file, null, target));
        assertAllChunks(file, chunks);
    }

    @Test
    void regionEntirelyNearAPlayerIsLeftAlone() throws Exception {
        Path file = tempDir.resolve("region/r.0.0.linear");
        writeFullRegion(file);
        BitSet all = new BitSet(1024);
        all.set(0, 1024);
        assertEquals(IdleRecompressor.RecompressOutcome.ALREADY_OPTIMAL,
                IdleRecompressor.recompressToCold(file, 12, all).outcome());
    }

    @Test
    void hotWritesNearThePlayerKeepTheColdSegment() throws Exception {
        Path file = tempDir.resolve("region/r.0.0.linear");
        Map<ChunkPos, CompoundTag> chunks = writeFullRegion(file);
        BitSet keepHot = PlayerProximityTestHooks.mask(
                new long[]{com.ryanmichalak.intercooler.PlayerProximity.packChunk(3, 3)}, 0, 0, 3);
        assertEquals(IdleRecompressor.RecompressOutcome.UPGRADED,
                IdleRecompressor.recompressToCold(file, 12, keepHot).outcome());

        LinearRegionFile region = new LinearRegionFile(file, false);
        try {
            for (int i = 0; i < 6; i++) {
                ChunkPos changed = new ChunkPos(i, 2);
                try (DataOutputStream out = region.write(changed)) { NbtIo.write(chunk(i, 2, 2), out); }
                chunks.put(changed, chunk(i, 2, 2));
            }
            region.flush(false);
        } finally {
            LinearRegionFile.ALL_OPEN.remove(region);
            region.releaseChunkData();
        }
        RegionTierScanner.ChunkTable t = RegionTierScanner.chunkTable(file);
        assertTrue(t.present().cardinality() - t.hot().cardinality() > 900, "the far chunks stay in the segment");
        assertAllChunks(file, chunks);
    }

    @Test
    void cachedCleanCopyIsDroppedSoItDoesNotFlushTheRegionHotAgain() throws Exception {
        Path file = tempDir.resolve("region/r.0.0.linear");
        Map<ChunkPos, CompoundTag> chunks = writeFullRegion(file);
        LinearRegionFile region = new LinearRegionFile(file, false);
        try {
            try (DataInputStream in = region.read(new ChunkPos(1, 1))) { assertNotNull(in); }
            assertEquals(IdleRecompressor.RecompressOutcome.UPGRADED,
                    IdleRecompressor.recompressToCold(file, 12, null).outcome());
            // A later write must start from the cold file, keeping the other chunks in the segment.
            ChunkPos changed = new ChunkPos(9, 9);
            try (DataOutputStream out = region.write(changed)) { NbtIo.write(chunk(9, 9, 3), out); }
            chunks.put(changed, chunk(9, 9, 3));
            region.flush(false);
        } finally {
            LinearRegionFile.ALL_OPEN.remove(region);
            region.releaseChunkData();
        }
        RegionTierScanner.ChunkTable t = RegionTierScanner.chunkTable(file);
        assertEquals(1, t.hot().cardinality(), "only the rewritten chunk is hot");
        assertAllChunks(file, chunks);
    }

    @Test
    void regionCoordsParseOnlyRegionNames() {
        assertArrayEquals(new int[]{-3, 7}, IdleRecompressor.regionCoords(Path.of("r.-3.7.linear")));
        assertNull(IdleRecompressor.regionCoords(Path.of("r.1.2.linear.wip")));
        assertNull(IdleRecompressor.regionCoords(Path.of("x.1.2.linear")));
    }
}
