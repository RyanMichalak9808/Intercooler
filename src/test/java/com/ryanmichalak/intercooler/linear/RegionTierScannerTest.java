package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.LinearTestSupport;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RegionTierScannerTest {

    @TempDir
    Path world;

    @BeforeEach
    void setUp() { LinearTestSupport.resetState(); RegionTierScanner.resetForTest(); }

    @AfterEach
    void tearDown() { LinearTestSupport.resetState(); RegionTierScanner.resetForTest(); }

    private static Map<ChunkPos, CompoundTag> chunks(int n, int version) {
        Map<ChunkPos, CompoundTag> m = new HashMap<>();
        for (int i = 0; i < n; i++) {
            CompoundTag tag = LinearTestData.simpleChunk("v" + version, i % 32, i / 32);
            tag.putLongArray("payload", new long[]{i, version, 7L * i});
            m.put(new ChunkPos(i % 32, i / 32), tag);
        }
        return m;
    }

    @Test
    void countsHotMixedAndColdRegions() throws IOException {
        Path region = world.resolve("dimensions/minecraft/overworld/region");
        Path hot = region.resolve("r.0.0.linear");
        Path cold = region.resolve("r.1.0.linear");
        Path mixed = region.resolve("r.2.0.linear");
        LinearTestData.writeRegion(hot, chunks(40, 1));
        LinearTestData.writeRegion(cold, chunks(50, 1));
        LinearTestData.writeRegion(mixed, chunks(60, 1));
        assertEquals(IdleRecompressor.RecompressOutcome.UPGRADED, IdleRecompressor.recompressToCold(cold, 19).outcome());
        IdleRecompressor.recompressToCold(mixed, 19);
        LinearRegionFile r = new LinearRegionFile(mixed, false);
        try {
            CompoundTag changed = LinearTestData.simpleChunk("v2", 5, 0);
            try (DataOutputStream out = r.write(new ChunkPos(5, 0))) { NbtIo.write(changed, out); }
            r.flush(false);
        } finally {
            LinearRegionFile.ALL_OPEN.remove(r);
            r.releaseChunkData();
        }
        // Ignored: temp files and backups.
        Files.writeString(region.resolve("r.3.0.linear.wip"), "x");
        Files.writeString(region.resolve("r.3.0.linear.bak"), "x");

        RegionTierScanner.Result t = RegionTierScanner.scan(world);
        assertEquals(1, t.hotRegions());
        assertEquals(1, t.coldRegions());
        assertEquals(1, t.mixedRegions());
        assertEquals(0, t.legacyRegions());
        assertEquals(0, t.unreadable());
        assertEquals(40 + 1, t.hotChunks());
        assertEquals(50 + 59, t.coldChunks());
        assertEquals(Files.size(hot), t.hotBytes());
        assertEquals(Files.size(cold), t.coldBytes());
        assertTrue(t.estimatedSavingsBytes() > 0);
        assertTrue(t.estimatedSavingsBytes() < t.hotFrameBytes());
        assertFalse(t.hotLevelSummary().equals("none"));
        assertTrue(t.logLine().contains("hot=1"), t.logLine());
    }

    @Test
    void legacyAndGarbageFilesAreCountedSeparately() throws IOException {
        Path region = world.resolve("region");
        Files.createDirectories(region);
        byte[] legacy = new byte[64];
        legacy[8] = 2; // stock LinearReader v2 version byte
        Files.write(region.resolve("r.0.0.linear"), legacy);
        byte[] bad = new byte[64];
        bad[8] = IcRegionCodec.IC_VERSION;
        bad[38] = 1; // claims an embedded dictionary that is not there
        bad[39] = 0x7f;
        Files.write(region.resolve("r.1.0.linear"), bad);

        RegionTierScanner.Result t = RegionTierScanner.scan(world);
        assertEquals(1, t.legacyRegions());
        assertEquals(1, t.unreadable());
        assertEquals(0, t.hotRegions() + t.coldRegions() + t.mixedRegions());
    }

    @Test
    void savingsEstimateUsesTheRatio() {
        assertEquals(0L, RegionTierScanner.estimateSavings(0L, 0.6));
        assertEquals(400L, RegionTierScanner.estimateSavings(1000L, 0.6));
        assertEquals(0L, RegionTierScanner.estimateSavings(1000L, 1.0));
    }

    @Test
    void rescanReusesUnchangedHeadersAndSeesRewrites() throws IOException {
        Path region = world.resolve("dimensions/minecraft/overworld/region");
        Path a = region.resolve("r.0.0.linear");
        Path b = region.resolve("r.1.0.linear");
        LinearTestData.writeRegion(a, chunks(40, 1));
        LinearTestData.writeRegion(b, chunks(30, 1));
        RegionTierScanner.Result first = RegionTierScanner.scan(world);
        assertEquals(2, RegionTierScanner.indexSize());
        assertEquals(0, first.coldChunks());
        assertEquals(IdleRecompressor.RecompressOutcome.UPGRADED, IdleRecompressor.recompressToCold(b, 19).outcome());
        RegionTierScanner.Result second = RegionTierScanner.scan(world);
        assertEquals(30, second.coldChunks(), "a rewritten file is read again");
        Files.delete(a);
        RegionTierScanner.scan(world);
        assertEquals(1, RegionTierScanner.indexSize(), "deleted files leave the index");
    }
}
