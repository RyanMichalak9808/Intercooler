package com.ryanmichalak.intercooler.voxyserver;

import com.ryanmichalak.intercooler.LinearTestSupport;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChunkRelightTest {

    @BeforeEach
    void setUp() { LinearTestSupport.resetState(); }

    /** Three sections: stone, a stone roof at y 24 over half the chunk with a glowstone below it, and air. */
    private static CompoundTag chunk(boolean lit) {
        CompoundTag chunk = new CompoundTag();
        chunk.putBoolean("isLightOn", lit);
        ListTag sections = new ListTag();
        sections.add(section(0, new int[4096], Blocks.STONE));
        int[] middle = new int[4096];
        for (int z = 0; z < 16; z++) for (int x = 0; x < 8; x++) middle[8 << 8 | z << 4 | x] = 1;
        middle[2 << 8] = 2;
        sections.add(section(1, middle, Blocks.AIR, Blocks.STONE, Blocks.GLOWSTONE));
        sections.add(section(2, new int[4096], Blocks.AIR));
        chunk.put("sections", sections);
        return chunk;
    }

    private static CompoundTag section(int y, int[] ids, Block... palette) {
        ListTag states = new ListTag();
        for (Block b : palette) states.add(NbtUtils.writeBlockState(b.defaultBlockState()));
        CompoundTag blocks = new CompoundTag();
        blocks.put("palette", states);
        if (palette.length > 1) {
            long[] data = new long[256];
            for (int i = 0; i < 4096; i++) data[i >> 4] |= (long) ids[i] << ((i & 15) * 4);
            blocks.putLongArray("data", data);
        }
        CompoundTag section = new CompoundTag();
        section.putInt("Y", y);
        section.put("block_states", blocks);
        return section;
    }

    private static int light(CompoundTag chunk, String key, int x, int y, int z) {
        CompoundTag section = (CompoundTag) chunk.getList("sections").orElseThrow().get(y >> 4);
        byte[] data = section.getByteArray(key).orElse(null);
        if (data == null) return 0;
        int i = (y & 15) << 8 | z << 4 | x;
        return data[i >> 1] >> ((i & 1) * 4) & 15;
    }

    @Test
    void skyLightFallsStraightDownAndFadesUnderARoof() {
        CompoundTag c = chunk(false);
        assertTrue(ChunkRelight.addMissingLight(c, true));
        assertEquals(15, light(c, "SkyLight", 3, 40, 3), "open sky");
        assertEquals(15, light(c, "SkyLight", 3, 25, 3), "on the roof");
        assertEquals(15, light(c, "SkyLight", 8, 16, 3), "ground beside the roof");
        assertEquals(14, light(c, "SkyLight", 7, 20, 3), "one step under the roof");
        assertEquals(10, light(c, "SkyLight", 3, 20, 3), "five steps under the roof");
        assertEquals(0, light(c, "SkyLight", 3, 24, 3), "inside the roof");
        assertEquals(0, light(c, "SkyLight", 3, 8, 3), "underground");
    }

    @Test
    void glowingBlocksGiveBlockLight() {
        CompoundTag c = chunk(false);
        ChunkRelight.addMissingLight(c, true);
        assertEquals(15, light(c, "BlockLight", 0, 18, 0));
        assertEquals(14, light(c, "BlockLight", 1, 18, 0));
        assertEquals(11, light(c, "BlockLight", 2, 18, 2));
    }

    @Test
    void noSkyLightInDimensionsWithoutSky() {
        CompoundTag c = chunk(false);
        ChunkRelight.addMissingLight(c, false);
        assertEquals(0, light(c, "SkyLight", 3, 40, 3));
        assertEquals(15, light(c, "BlockLight", 0, 18, 0));
    }

    @Test
    void chunksWithLightAreLeftAlone() {
        CompoundTag c = chunk(true);
        CompoundTag before = c.copy();
        assertFalse(ChunkRelight.addMissingLight(c, true));
        assertEquals(before, c);
    }
}
