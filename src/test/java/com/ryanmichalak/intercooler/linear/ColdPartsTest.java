package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.LinearTestSupport;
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
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Multi-part cold segments for very tall regions (1.0.3). */
class ColdPartsTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() { LinearTestSupport.resetState(); }

    @AfterEach
    void tearDown() {
        IdleRecompressor.testPartBudgetOverride = 0L;
        LinearTestSupport.resetState();
    }

    private static IcRegionCodec.Decoded decodePayload(byte[] payload) throws IOException {
        return IcRegionCodec.decode(payload, payload.length);
    }

    @Test
    void tallRegionSplitsIntoPartsAndRoundTripsExactly() throws IOException {
        byte[] body = TallRegionData.body(300, 60, 7L);
        long budget = body.length / 6;
        IcRegionCodec.ColdResult cold = IcRegionCodec.encodeCold(body,
                new IcRegionCodec.ColdOptions(9, 23, budget, false));
        assertTrue(cold.parts() >= 5, "expected several parts, got " + cold.parts());
        assertTrue(cold.usedColumns());
        IcRegionCodec.Decoded d = decodePayload(cold.payload());
        assertEquals(IcRegionCodec.SEG_MULTI, d.segment.codec());
        assertEquals(300, d.inSegment.cardinality());
        assertArrayEquals(body, d.body);
        // member sizes in the union header must cover every part
        assertTrue(IcRegionCodec.segmentMemberRaw(d.segment) > 0);
    }

    @Test
    void regionThatFitsOnePartKeepsTheOldSingleSegmentLayout() throws IOException {
        byte[] body = TallRegionData.body(64, 24, 3L);
        IcRegionCodec.ColdResult cold = IcRegionCodec.encodeCold(body,
                new IcRegionCodec.ColdOptions(9, 23, 64L << 20, false));
        assertEquals(1, cold.parts());
        IcRegionCodec.Decoded d = decodePayload(cold.payload());
        assertEquals(IcRegionCodec.SEG_ZSTD_COLUMN, d.segment.codec());
        assertArrayEquals(body, d.body);
        // Same bytes as the 1.0.2 encoder (one part, unbounded) apart from the window cap.
        IcRegionCodec.ColdResult old = IcRegionCodec.encodeCold(body, 9, false);
        assertArrayEquals(body, decodePayload(old.payload()).body);
    }

    @Test
    void multiPartWithLightStrippingRoundTripsTheStrippedChunks() throws IOException {
        byte[] body = TallRegionData.body(120, 40, 11L);
        IcRegionCodec.ColdResult cold = IcRegionCodec.encodeCold(body,
                new IcRegionCodec.ColdOptions(6, 23, body.length / 4, true));
        assertTrue(cold.parts() >= 3);
        IcRegionCodec.Decoded d = decodePayload(cold.payload());
        assertTrue(d.segment.lightStripped());
        assertTrue(d.body.length < body.length, "stripped body should be smaller");
        assertEquals(120, d.inSegment.cardinality());
    }

    @Test
    void corruptPartCountIsRejectedNotMisread() throws IOException {
        byte[] body = TallRegionData.body(100, 30, 5L);
        IcRegionCodec.ColdResult cold = IcRegionCodec.encodeCold(body,
                new IcRegionCodec.ColdOptions(3, 23, body.length / 3, false));
        IcRegionCodec.Decoded d = decodePayload(cold.payload());
        byte[] seg = d.segment.bytes();
        int members = d.inSegment.cardinality();
        seg[128 + members * 4] = 0; // part count
        IcRegionCodec.Segment broken = new IcRegionCodec.Segment(d.segment.codec(), seg, d.segment.rawLen(), false);
        assertThrows(IOException.class, () -> IcRegionCodec.decodeSegment(broken));
    }

    private static CompoundTag chunk(int x, int z, int version) {
        CompoundTag tag = LinearTestData.simpleChunk("v" + version, x, z);
        tag.putInt("ic_version", version);
        tag.putLongArray("payload", new long[]{x, z, version, 42L * version});
        return tag;
    }

    @Test
    void multiPartColdFileSurvivesHotRewritesAndReopen() throws Exception {
        IdleRecompressor.testPartBudgetOverride = 4096;
        Path file = tempDir.resolve("region/r.0.0.linear");
        Map<ChunkPos, CompoundTag> chunks = new HashMap<>();
        for (int i = 0; i < 96; i++) chunks.put(new ChunkPos(i % 32, i / 32), chunk(i % 32, i / 32, 1));
        LinearTestData.writeRegion(file, chunks);

        assertEquals(IdleRecompressor.RecompressOutcome.UPGRADED,
                IdleRecompressor.recompressToCold(file, 12).outcome());
        LinearRegionFile.EncodedLinearFile enc = LinearRegionFile.readEncodedLinearFile(file);
        assertEquals(IcRegionCodec.TIER_COLD, enc.compressedBody[0]);
        IcRegionCodec.Decoded d = IcRegionCodec.decode(enc.compressedBody, enc.compressedBodyLength);
        assertEquals(IcRegionCodec.SEG_MULTI, d.segment.codec());

        LinearRegionFile region = new LinearRegionFile(file, false);
        try {
            ChunkPos changed = new ChunkPos(7, 1);
            try (DataOutputStream out = region.write(changed)) { NbtIo.write(chunk(7, 1, 2), out); }
            region.flush(false);
            chunks.put(changed, chunk(7, 1, 2));
        } finally {
            LinearRegionFile.ALL_OPEN.remove(region);
            region.releaseChunkData();
        }
        assertTrue(LinearRegionFile.verifyOnDisk(file, true).ok);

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
        // A second cold pass on the mixed file packs everything again.
        assertEquals(IdleRecompressor.RecompressOutcome.UPGRADED,
                IdleRecompressor.recompressToCold(file, 13).outcome());
        assertTrue(LinearRegionFile.verifyOnDisk(file, true).ok);
    }
}
