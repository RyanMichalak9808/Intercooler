package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.LinearTestSupport;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 1.2.0: open regions stay packed in memory and cold files are unpacked piece by piece. */
class PackedRegionTest {

    private static final int CHUNKS = 256;
    private static final int SECTIONS = 40;

    @TempDir
    Path dir;

    @BeforeEach
    void setUp() { LinearTestSupport.resetState(); }

    @AfterEach
    void tearDown() {
        IdleRecompressor.testPartBudgetOverride = 0L;
        LinearTestSupport.resetState();
    }

    private static ChunkPos pos(int i) { return new ChunkPos(i & 31, i >> 5); }

    /** Writes a tall region and returns the chunk bytes it holds. */
    private byte[][] writeTall(Path file) throws IOException {
        byte[] body = TallRegionData.body(CHUNKS, SECTIONS, 5L);
        byte[][] chunks = new byte[CHUNKS][];
        ByteBuffer header = ByteBuffer.wrap(body);
        int at = IcRegionCodec.INNER_HEADER_SIZE;
        for (int i = 0; i < CHUNKS; i++) {
            int len = header.getInt();
            header.getInt();
            chunks[i] = Arrays.copyOfRange(body, at, at += len);
        }
        LinearRegionFile r = new LinearRegionFile(file, false);
        for (int i = 0; i < CHUNKS; i++) write(r, i, chunks[i]);
        r.flush(false);
        close(r);
        return chunks;
    }

    private static void write(LinearRegionFile r, int i, byte[] data) throws IOException {
        try (OutputStream out = r.write(pos(i))) { out.write(data); }
    }

    private static byte[] read(LinearRegionFile r, int i) throws IOException {
        try (DataInputStream in = r.read(pos(i))) { return in == null ? null : in.readAllBytes(); }
    }

    private static void close(LinearRegionFile r) {
        LinearRegionFile.ALL_OPEN.remove(r);
        r.releaseChunkData();
    }

    private static void awaitPacked() throws InterruptedException {
        long end = System.nanoTime() + 20_000_000_000L;
        while (RegionPacker.waitingBytes() > 0L && System.nanoTime() < end) Thread.sleep(5);
        assertEquals(0L, RegionPacker.waitingBytes(), "unpacked bytes must not stay behind");
    }

    private void cold(Path file, long pieceBytes) throws IOException {
        IdleRecompressor.testPartBudgetOverride = pieceBytes;
        assertEquals(IdleRecompressor.RecompressOutcome.UPGRADED, IdleRecompressor.recompressToCold(file, 5).outcome());
    }

    private static int pieces(Path file) throws IOException { return RegionTierScanner.chunkTable(file).pieces(); }

    @Test
    void openRegionsCostAboutAsMuchMemoryAsTheirFile() throws Exception {
        Path file = dir.resolve("r.0.0.linear");
        byte[][] chunks = writeTall(file);
        long raw = Arrays.stream(chunks).mapToLong(c -> c.length).sum();
        LinearRegionFile r = new LinearRegionFile(file, false);
        for (int i = 0; i < CHUNKS; i++) assertArrayEquals(chunks[i], read(r, i));
        awaitPacked();
        assertTrue(r.estimateRamBytes() < raw / 3, r.estimateRamBytes() + " of " + raw);
        for (int i = 0; i < CHUNKS; i++) write(r, i, chunks[i]); // unsaved chunks are packed as well
        awaitPacked();
        assertTrue(r.isDirty());
        assertTrue(r.estimateRamBytes() < raw / 3, r.estimateRamBytes() + " of " + raw);
        for (int i = 0; i < CHUNKS; i++) assertArrayEquals(chunks[i], read(r, i));
        close(r);
    }

    @Test
    void oneChunkUnpacksOnlyItsPiece() throws Exception {
        Path file = dir.resolve("r.0.0.linear");
        byte[][] chunks = writeTall(file);
        long raw = Arrays.stream(chunks).mapToLong(c -> c.length).sum();
        cold(file, raw / 8);
        assertTrue(pieces(file) >= 8);
        LinearRegionFile r = new LinearRegionFile(file, false);
        assertArrayEquals(chunks[100], read(r, 100));
        awaitPacked();
        assertTrue(r.estimateRamBytes() < Files.size(file) + raw / 8, "only one piece may have been unpacked");
        for (int i = 0; i < CHUNKS; i++) assertArrayEquals(chunks[i], read(r, i));
        close(r);
    }

    @Test
    void onlyRewrittenPiecesTurnHot() throws Exception {
        Path file = dir.resolve("r.0.0.linear");
        byte[][] chunks = writeTall(file);
        long raw = Arrays.stream(chunks).mapToLong(c -> c.length).sum();
        cold(file, raw / 4);
        int before = pieces(file);
        LinearRegionFile r = new LinearRegionFile(file, false);
        for (int i = 0; i < 50; i++) { // most of the first piece, never read before
            chunks[i] = TallRegionData.chunk(i & 31, i >> 5, SECTIONS, 99L);
            write(r, i, chunks[i]);
        }
        r.flush(false);
        assertEquals(before - 1, pieces(file));
        for (int i = 0; i < CHUNKS; i++) assertArrayEquals(chunks[i], read(r, i));
        chunks[200] = chunks[3];
        write(r, 200, chunks[200]); // a second save must agree with the first
        r.flush(false);
        close(r);
        assertTrue(LinearRegionFile.verifyOnDisk(file, true).ok);
        LinearRegionFile again = new LinearRegionFile(file, false);
        for (int i = 0; i < CHUNKS; i++) assertArrayEquals(chunks[i], read(again, i));
        close(again);
    }

    @Test
    void bigPiecesAreRecognised() throws Exception {
        Path file = dir.resolve("r.0.0.linear");
        long raw = Arrays.stream(writeTall(file)).mapToLong(c -> c.length).sum();
        cold(file, raw * 2);
        assertEquals(1, pieces(file));
        IdleRecompressor.testPartBudgetOverride = raw / 8;
        assertTrue(IdleRecompressor.hasBigPieces(RegionTierScanner.chunkTable(file)));
        writeTall(file);
        cold(file, raw / 8);
        assertFalse(IdleRecompressor.hasBigPieces(RegionTierScanner.chunkTable(file)));
    }

    /** A region unloaded between two steps of a read or write used to report chunks as missing, or save without them. */
    @Test
    void unloadingNeverHidesOrLosesChunks() throws Exception {
        Path file = dir.resolve("r.0.0.linear");
        byte[][] chunks = writeTall(file);
        cold(file, 1L << 20);
        LinearRegionFile r = new LinearRegionFile(file, false);
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread unloader = new Thread(() -> {
            while (!stop.get()) r.releaseResidentDataIfPossible();
        });
        Thread flusher = new Thread(() -> {
            try {
                while (!stop.get()) { r.flush(false); Thread.sleep(1); }
            } catch (Throwable t) { failure.compareAndSet(null, t); }
        });
        Thread[] users = new Thread[3];
        for (int u = 0; u < users.length; u++) {
            final int user = u;
            users[u] = new Thread(() -> {
                try {
                    java.util.Random rnd = new java.util.Random(user);
                    for (int n = 0; n < 400; n++) {
                        int i = rnd.nextInt(CHUNKS / 3) * 3 + user;
                        if (i >= CHUNKS) continue;
                        if (n % 4 == 0) write(r, i, chunks[i] = TallRegionData.chunk(i & 31, i >> 5, 8, n));
                        assertArrayEquals(chunks[i], read(r, i), "chunk " + i);
                        assertTrue(r.hasChunk(pos(i)));
                    }
                } catch (Throwable t) { failure.compareAndSet(null, t); }
            });
        }
        unloader.start();
        flusher.start();
        for (Thread t : users) t.start();
        for (Thread t : users) t.join(60_000);
        stop.set(true);
        unloader.join();
        flusher.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
        r.flush(false);
        close(r);
        LinearRegionFile check = new LinearRegionFile(file, false);
        for (int i = 0; i < CHUNKS; i++) assertArrayEquals(chunks[i], read(check, i), "chunk " + i);
        close(check);
    }
}
