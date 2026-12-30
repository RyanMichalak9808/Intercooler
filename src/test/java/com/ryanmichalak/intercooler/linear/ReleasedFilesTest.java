package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.LinearTestSupport;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Worlds must outlive every update: region files written by released versions stay readable, byte for byte, and can be
 * written to. The files in {@code src/test/resources/released} came out of the released jars. Never regenerate or delete
 * one; when a release changes what is written to disk, add files made with that release's jar.
 */
class ReleasedFilesTest {
    /** The 48 chunks in each file, one after the other. */
    private static final String CONTENT = "7cea9c9edcb069a5af2b2b0048516f9feeb161bb58896780b58eda17213974a5";

    @TempDir
    Path dir;

    @BeforeEach
    void setUp() { LinearTestSupport.resetState(); }

    @AfterEach
    void tearDown() { LinearTestSupport.resetState(); }

    private Path released(String name) throws IOException {
        Path file = dir.resolve("r.0.0.linear");
        try (InputStream in = getClass().getResourceAsStream("/released/" + name + ".linear")) {
            Files.copy(in, file);
        }
        return file;
    }

    private static String content(LinearRegionFile r) throws Exception {
        MessageDigest all = MessageDigest.getInstance("SHA-256");
        for (int i = 0; i < 48; i++) {
            try (DataInputStream in = r.read(new ChunkPos(i & 31, i >> 5))) {
                assertNotNull(in, "chunk " + i + " is missing");
                all.update(in.readAllBytes());
            }
        }
        assertNull(r.read(new ChunkPos(20, 1)));
        return HexFormat.of().formatHex(all.digest());
    }

    private static void close(LinearRegionFile r) {
        LinearRegionFile.ALL_OPEN.remove(r);
        r.releaseChunkData();
    }

    @ParameterizedTest
    @ValueSource(strings = {"linearreader-v1", "1.0.0-hot", "1.0.0-cold", "1.0.3-cold-parts", "1.3.2-hot", "1.3.2-cold", "1.3.2-cold-parts"})
    void everyReleasedFormatStaysReadableAndWritable(String name) throws Exception {
        Path file = released(name);
        assertTrue(LinearRegionFile.verifyOnDisk(file).ok);
        LinearRegionFile r = new LinearRegionFile(file, false);
        assertEquals(CONTENT, content(r));
        // a player changes one chunk; the others must come through the rewrite untouched
        byte[] first;
        try (DataInputStream in = r.read(new ChunkPos(0, 0))) { first = in.readAllBytes(); }
        try (OutputStream out = r.write(new ChunkPos(0, 0))) { out.write(first); }
        r.flush(false);
        close(r);
        r = new LinearRegionFile(file, false);
        assertEquals(CONTENT, content(r));
        close(r);
        // and packing it again keeps everything
        IdleRecompressor.recompressToCold(file, 5);
        r = new LinearRegionFile(file, false);
        assertEquals(CONTENT, content(r));
        close(r);
    }

    @Test
    void theVersionByteOfNewFilesIsKnownToEveryRelease() {
        // Raising it would lock worlds out of the release before. If that is ever needed, old readers must stay as well.
        assertEquals((byte) 'I', IcRegionCodec.IC_VERSION);
    }
}
