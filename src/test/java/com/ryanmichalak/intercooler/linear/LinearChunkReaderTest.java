package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.LinearTestSupport;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class LinearChunkReaderTest {

    private static final int CHUNKS = 96;

    @TempDir
    Path dir;

    @BeforeEach
    void setUp() { LinearTestSupport.resetState(); }

    @AfterEach
    void tearDown() { LinearTestSupport.resetState(); }

    private byte[][] write(Path file) throws IOException {
        byte[] body = TallRegionData.body(CHUNKS, 20, 7L);
        byte[][] chunks = new byte[1024][];
        ByteBuffer header = ByteBuffer.wrap(body);
        int at = IcRegionCodec.INNER_HEADER_SIZE;
        LinearRegionFile region = new LinearRegionFile(file, false);
        for (int i = 0; i < CHUNKS; i++) {
            int len = header.getInt();
            header.getInt();
            chunks[i] = Arrays.copyOfRange(body, at, at += len);
            try (OutputStream out = region.write(new ChunkPos(i & 31, i >> 5))) { out.write(chunks[i]); }
        }
        region.flush(false);
        LinearRegionFile.ALL_OPEN.remove(region);
        region.releaseChunkData();
        return chunks;
    }

    private static byte[][] readAll(Path file) throws IOException {
        byte[][] out = new byte[1024][];
        LinearChunkReader.forEachChunk(file, (i, nbt) -> {
            assertNull(out[i], "chunk " + i + " came twice");
            out[i] = nbt;
        });
        return out;
    }

    @Test
    void readsHotRegionsWithoutOpeningThem() throws IOException {
        Path file = dir.resolve("r.0.0.linear");
        byte[][] chunks = write(file);
        assertArrayEquals(chunks, readAll(file));
        assertTrue(LinearRegionFile.ALL_OPEN.isEmpty());
    }

    @Test
    void leavesDamagedFilesWhereTheyAre() throws IOException {
        Path file = dir.resolve("r.0.0.linear");
        write(file);
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length / 2] ^= 0x55;
        Files.write(file, bytes);
        assertThrows(IOException.class, () -> readAll(file));
        assertArrayEquals(bytes, Files.readAllBytes(file));
    }
}
