package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.LinearTestSupport;
import com.ryanmichalak.intercooler.config.IntercoolerConfig;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Old hot frames must stay readable forever, so the built-in dictionaries are
 * pinned. If this test fails because a dictionary file changed: restore the old
 * file and add the new one under a new name as a new BUILTIN entry instead.
 */
class IcDictionariesTest {

    /** resource -> SHA-256 of the exact bytes every release must keep shipping. */
    private static final Map<String, String> PINNED_SHA256 = Map.of(
            "ttd-hot-v1.zdict", "1dbc784790b1bcae24e1b6e33d165b671e2f70322bb66dee853c8850570ada9a");

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() { LinearTestSupport.resetState(); }

    @AfterEach
    void tearDown() {
        IntercoolerConfig.setTiering(true, 22, false, 1);
        LinearTestSupport.resetState();
    }

    @Test
    void everyPinnedDictionaryIsStillShippedUnchanged() throws Exception {
        Set<String> listed = new HashSet<>();
        Set<Integer> ids = new HashSet<>();
        for (IcDictionaries.Builtin b : IcDictionaries.BUILTIN) {
            listed.add(b.resource());
            assertTrue(ids.add(b.id()), "duplicate dictionary id " + Integer.toHexString(b.id()));
            byte[] bytes = load(b.resource());
            assertEquals(b.id(), IcDictionaries.idOf(bytes), b.resource() + " no longer matches its pinned id");
            IcDictionaries.Dict d = IcDictionaries.byId(b.id());
            assertNotNull(d, b.resource() + " is not registered");
            assertTrue(d.builtin());
        }
        for (Map.Entry<String, String> e : PINNED_SHA256.entrySet()) {
            assertTrue(listed.contains(e.getKey()), e.getKey() + " was removed from BUILTIN");
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(load(e.getKey())));
            assertEquals(e.getValue(), sha, e.getKey() + " changed; old hot frames would not decode");
        }
    }

    @Test
    void framesWrittenWithTheDictionaryStillReadWhenDictionariesAreTurnedOff() throws IOException {
        Path file = tempDir.resolve("region/r.0.0.linear");
        Map<ChunkPos, CompoundTag> chunks = new HashMap<>();
        for (int i = 0; i < 20; i++) chunks.put(new ChunkPos(i, 0), LinearTestData.simpleChunk("d" + i, i, 0));
        IntercoolerConfig.setTiering(true, 22, false, 1);
        LinearTestData.writeRegion(file, chunks);

        LinearRegionFile.EncodedLinearFile enc = LinearRegionFile.readEncodedLinearFile(file);
        IcRegionCodec.Decoded d = IcRegionCodec.decode(enc.compressedBody, enc.compressedBodyLength);
        assertNotNull(d.dict, "hot frames should use the built-in dictionary");
        assertEquals(IcDictionaries.BUILTIN[IcDictionaries.BUILTIN.length - 1].id(), d.dict.id());

        IntercoolerConfig.setTiering(false, 22, false, 1);
        LinearRegionFile region = new LinearRegionFile(file, false);
        try {
            for (Map.Entry<ChunkPos, CompoundTag> e : chunks.entrySet()) {
                try (DataInputStream in = region.read(e.getKey())) {
                    assertEquals(e.getValue(), NbtIo.read(in));
                }
            }
        } finally {
            LinearRegionFile.ALL_OPEN.remove(region);
            region.releaseChunkData();
        }
    }

    @Test
    void atomicReplaceLeavesOnlyTheNewFile() throws IOException {
        Path target = tempDir.resolve("r.0.0.linear");
        Files.write(target, new byte[]{1, 2, 3});
        Path tmp = tempDir.resolve("r.0.0.linear.wip");
        byte[] data = {9, 8, 7, 6, 5};
        AtomicFiles.replace(tmp, target, data, 1, 3);
        assertArrayEquals(new byte[]{8, 7, 6}, Files.readAllBytes(target));
        assertFalse(Files.exists(tmp));
    }

    private static byte[] load(String name) throws IOException {
        try (InputStream in = IcDictionaries.class.getResourceAsStream("/assets/intercooler/dict/" + name)) {
            assertNotNull(in, name + " is missing from the jar");
            return in.readAllBytes();
        }
    }
}
