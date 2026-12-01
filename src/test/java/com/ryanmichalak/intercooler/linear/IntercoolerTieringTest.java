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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Hot frames, cold segments, and the flush/recompress race (the Chunky case). */
class IntercoolerTieringTest {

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

    private static void write(LinearRegionFile region, ChunkPos pos, CompoundTag tag) throws IOException {
        try (DataOutputStream out = region.write(pos)) {
            NbtIo.write(tag, out);
        }
    }

    private static CompoundTag read(LinearRegionFile region, ChunkPos pos) throws IOException {
        try (DataInputStream in = region.read(pos)) {
            return in == null ? null : NbtIo.read(in);
        }
    }

    private static CompoundTag readFresh(Path file, ChunkPos pos) throws IOException {
        LinearRegionFile region = new LinearRegionFile(file, false);
        try {
            return read(region, pos);
        } finally {
            LinearRegionFile.ALL_OPEN.remove(region);
            region.releaseChunkData();
        }
    }

    @Test
    void hotFilesUseTheIntercoolerFormatAndReadBack() throws IOException {
        Path file = tempDir.resolve("region/r.0.0.linear");
        Map<ChunkPos, CompoundTag> chunks = new HashMap<>();
        for (int i = 0; i < 40; i++) chunks.put(new ChunkPos(i % 32, i / 32), chunk(i % 32, i / 32, 1));
        LinearTestData.writeRegion(file, chunks);

        LinearRegionFile.EncodedLinearFile enc = LinearRegionFile.readEncodedLinearFile(file);
        assertEquals(IcRegionCodec.IC_VERSION, enc.version);
        assertEquals(IcRegionCodec.TIER_HOT, enc.compressedBody[0]);
        assertTrue(LinearRegionFile.verifyOnDisk(file, true).ok);
        for (Map.Entry<ChunkPos, CompoundTag> e : chunks.entrySet()) {
            assertEquals(e.getValue(), readFresh(file, e.getKey()));
        }
    }

    @Test
    void coldSegmentIsCarriedOverWhenOneChunkChanges() throws IOException, InterruptedException {
        Path file = tempDir.resolve("region/r.0.0.linear");
        Map<ChunkPos, CompoundTag> chunks = new HashMap<>();
        for (int i = 0; i < 64; i++) chunks.put(new ChunkPos(i % 32, i / 32), chunk(i % 32, i / 32, 1));
        LinearTestData.writeRegion(file, chunks);

        assertEquals(IdleRecompressor.RecompressOutcome.UPGRADED,
                IdleRecompressor.recompressToCold(file, 19).outcome());
        LinearRegionFile.EncodedLinearFile cold = LinearRegionFile.readEncodedLinearFile(file);
        assertEquals(IcRegionCodec.TIER_COLD, cold.compressedBody[0]);

        LinearRegionFile region = new LinearRegionFile(file, false);
        try {
            ChunkPos changed = new ChunkPos(3, 0);
            write(region, changed, chunk(3, 0, 2));
            region.flush(false);
            chunks.put(changed, chunk(3, 0, 2));
        } finally {
            LinearRegionFile.ALL_OPEN.remove(region);
            region.releaseChunkData();
        }

        LinearRegionFile.EncodedLinearFile mixed = LinearRegionFile.readEncodedLinearFile(file);
        IcRegionCodec.Decoded d = IcRegionCodec.decode(mixed.compressedBody, mixed.compressedBodyLength);
        assertNotNull(d.segment, "cold segment must be carried over, not recompressed");
        assertEquals(63, d.inSegment.cardinality());
        int frames = 0;
        for (byte[] f : d.frames) if (f != null) frames++;
        assertEquals(1, frames, "only the changed chunk becomes a hot frame");
        for (Map.Entry<ChunkPos, CompoundTag> e : chunks.entrySet()) {
            assertEquals(e.getValue(), readFresh(file, e.getKey()));
        }
    }

    @Test
    void mostlyRewrittenColdSegmentIsDropped() throws IOException {
        Path file = tempDir.resolve("region/r.0.0.linear");
        Map<ChunkPos, CompoundTag> chunks = new HashMap<>();
        for (int i = 0; i < 64; i++) chunks.put(new ChunkPos(i % 32, i / 32), chunk(i % 32, i / 32, 1));
        LinearTestData.writeRegion(file, chunks);
        IdleRecompressor.recompressToCold(file, 19);

        LinearRegionFile region = new LinearRegionFile(file, false);
        try {
            for (int i = 0; i < 40; i++) {
                ChunkPos p = new ChunkPos(i % 32, i / 32);
                write(region, p, chunk(i % 32, i / 32, 2));
                chunks.put(p, chunk(i % 32, i / 32, 2));
            }
            region.flush(false);
            // A second flush after more writes must also be consistent.
            ChunkPos last = new ChunkPos(5, 1);
            write(region, last, chunk(5, 1, 3));
            chunks.put(last, chunk(5, 1, 3));
            region.flush(false);
        } finally {
            LinearRegionFile.ALL_OPEN.remove(region);
            region.releaseChunkData();
        }

        LinearRegionFile.EncodedLinearFile enc = LinearRegionFile.readEncodedLinearFile(file);
        IcRegionCodec.Decoded d = IcRegionCodec.decode(enc.compressedBody, enc.compressedBodyLength);
        assertNull(d.segment, "a segment that is mostly superseded must be dropped");
        assertEquals(0, d.inSegment.cardinality());
        for (Map.Entry<ChunkPos, CompoundTag> e : chunks.entrySet()) {
            assertEquals(e.getValue(), readFresh(file, e.getKey()));
        }
    }

    @Test
    void lightStripperDropsLightAndClearsFlag() throws IOException {
        Random rnd = new Random(7);
        byte[] raw = NbtColumnCodecTest.syntheticChunk(rnd, 6);
        byte[] stripped = NbtLightStripper.strip(raw, 0, raw.length);
        assertNotNull(stripped);
        CompoundTag tag = NbtIo.read(new DataInputStream(new java.io.ByteArrayInputStream(stripped)));
        assertEquals(0, tag.getByteOr("isLightOn", (byte) 9));
        var sections = tag.getListOrEmpty("sections");
        assertEquals(6, sections.size());
        for (int i = 0; i < sections.size(); i++) {
            CompoundTag s = sections.getCompoundOrEmpty(i);
            assertFalse(s.contains("SkyLight"));
            assertFalse(s.contains("BlockLight"));
            assertTrue(s.contains("block_states"));
        }
    }

    /**
     * Chunky-style stress: several writer threads save chunks in bursts while a
     * flusher drains the region and the cold recompressor keeps trying to swap
     * the file. Afterwards every chunk on disk must be the last version written.
     */
    @Test
    void burstWritesNeverLoseDataToColdRecompression() throws Exception {
        Path file = tempDir.resolve("region/r.0.0.linear");
        Files.createDirectories(file.getParent());
        LinearRegionFile region = new LinearRegionFile(file, false);
        Map<Integer, Integer> lastVersion = new ConcurrentHashMap<>();
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger swaps = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        CountDownLatch writersDone = new CountDownLatch(3);

        for (int w = 0; w < 3; w++) {
            final int writer = w;
            threads.add(new Thread(() -> {
                try {
                    Random rnd = new Random(writer);
                    for (int n = 1; n <= 400; n++) {
                        int idx = writer * 300 + rnd.nextInt(300);
                        int version = n;
                        if (rnd.nextInt(25) == 0) Thread.sleep(3);
                        synchronized (lastVersion) {
                            write(region, new ChunkPos(idx % 32, idx / 32), chunk(idx % 32, idx / 32, version));
                            lastVersion.put(idx, version);
                        }
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    writersDone.countDown();
                }
            }, "writer-" + w));
        }
        threads.add(new Thread(() -> {
            try {
                while (!stop.get()) {
                    region.flush(false);
                    Thread.onSpinWait();
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        }, "flusher"));
        threads.add(new Thread(() -> {
            try {
                while (!stop.get()) {
                    if (Files.exists(file)) {
                        var r = IdleRecompressor.recompressToCold(file, 3);
                        if (r.outcome() == IdleRecompressor.RecompressOutcome.UPGRADED) swaps.incrementAndGet();
                    }
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        }, "recompressor"));

        threads.forEach(Thread::start);
        writersDone.await();
        stop.set(true);
        for (Thread t : threads) t.join(60_000);
        if (failure.get() != null) throw new AssertionError(failure.get());

        region.flush(false);
        LinearRegionFile.ALL_OPEN.remove(region);
        region.releaseChunkData();

        // One final cold pass on the quiet file, then check everything.
        IdleRecompressor.recompressToCold(file, 19);
        assertTrue(LinearRegionFile.verifyOnDisk(file, true).ok);
        LinearRegionFile check = new LinearRegionFile(file, false);
        try {
            for (Map.Entry<Integer, Integer> e : lastVersion.entrySet()) {
                int idx = e.getKey();
                CompoundTag tag = read(check, new ChunkPos(idx % 32, idx / 32));
                assertNotNull(tag, "chunk " + idx + " missing");
                assertEquals(e.getValue().intValue(), tag.getIntOr("ic_version", -1), "chunk " + idx + " is stale");
            }
        } finally {
            LinearRegionFile.ALL_OPEN.remove(check);
            check.releaseChunkData();
        }
        System.out.println("burst test: " + lastVersion.size() + " chunks, " + swaps.get() + " cold swaps");
    }
}
