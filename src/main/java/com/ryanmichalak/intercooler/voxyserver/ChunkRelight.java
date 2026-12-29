package com.ryanmichalak.intercooler.voxyserver;

import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.Shapes;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Works out light for a saved chunk that has none, for example one packed with {@code coldStripLight}.
 *
 * <p>Distant terrain is drawn with the light of the air next to it, so without this it would be
 * black. The rules are the game's own (15 straight down from the sky, one less per block sideways,
 * more through water and leaves), but each chunk is lit by itself: light that enters from the side
 * out of a neighbouring chunk is missing. That only shows in shade next to a chunk border.
 * The chunk on disk is not changed.
 */
public final class ChunkRelight {

    /** Open sky is written this many sections above a chunk's own terrain, for taller terrain next to it. */
    private static final int SKY_SECTIONS_ABOVE = 16;

    private static final Direction[] DIRS = Direction.values();
    private static final int OPAQUE = 15;

    /** damping | emission << 4 | closed faces << 8 */
    private static final ConcurrentHashMap<Tag, Integer> STATE_LIGHT = new ConcurrentHashMap<>();
    private static final ThreadLocal<ChunkRelight> INSTANCE = ThreadLocal.withInitial(ChunkRelight::new);

    private short[] cells = new short[0];
    private byte[] light = new byte[0];
    private int[] queue = new int[1 << 16];
    private int queued;
    private int height;

    private ChunkRelight() {}

    /** Adds light to {@code chunk} if it was saved without. Returns whether it did. */
    public static boolean addMissingLight(CompoundTag chunk, boolean hasSky) {
        if (chunk.getBooleanOr("isLightOn", false)) return false;
        return INSTANCE.get().relight(chunk, hasSky);
    }

    private boolean relight(CompoundTag chunk, boolean hasSky) {
        var list = chunk.getList("sections").orElse(null);
        if (list == null || list.isEmpty()) return false;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        for (Tag tag : list) {
            if (!(tag instanceof CompoundTag section) || !section.contains("block_states")) continue;
            int y = section.getIntOr("Y", Integer.MIN_VALUE);
            if (y == Integer.MIN_VALUE) return false;
            minY = Math.min(minY, y);
            maxY = Math.max(maxY, y);
        }
        if (minY > maxY || maxY - minY > 1023) return false;

        int sections = maxY - minY + 1;
        height = sections * 16;
        int size = height * 256;
        if (cells.length < size) {
            cells = new short[size];
            light = new byte[size];
        }
        Arrays.fill(cells, 0, size, (short) 0);
        CompoundTag[] tags = new CompoundTag[sections];
        int top = -1;
        boolean glows = false;
        for (Tag tag : list) {
            if (!(tag instanceof CompoundTag section) || !section.contains("block_states")) continue;
            int s = section.getIntOr("Y", 0) - minY;
            tags[s] = section;
            int found = readBlocks(section.getCompound("block_states").orElseThrow(), s * 4096);
            if ((found & 1) != 0) top = Math.max(top, s);
            if ((found & 2) != 0) glows = true;
        }

        int lit = Math.min(sections, top + 1 + SKY_SECTIONS_ABOVE);
        if (glows) {
            Arrays.fill(light, 0, size, (byte) 0);
            queued = 0;
            for (int i = 0; i < size; i++) {
                int emission = (cells[i] >> 4) & 15;
                if (emission != 0) {
                    light[i] = (byte) emission;
                    push(i);
                }
            }
            spread();
            store(tags, "BlockLight", sections);
        }
        if (hasSky) {
            Arrays.fill(light, 0, size, (byte) 0);
            queued = 0;
            sky();
            spread();
            store(tags, "SkyLight", lit);
        }
        return true;
    }

    /** Bit 0: something here is not see-through or not empty to light. Bit 1: something glows. */
    private int readBlocks(CompoundTag blockStates, int base) {
        var palette = blockStates.getList("palette").orElse(null);
        if (palette == null || palette.isEmpty()) return 0;
        int n = palette.size();
        short[] kinds = new short[n];
        int found = 0;
        for (int i = 0; i < n; i++) {
            kinds[i] = (short) stateLight(palette.get(i));
            if ((kinds[i] & 0xF0) != 0) found |= 2;
            if (!isAir(palette.get(i))) found |= 1;
        }
        long[] data = n == 1 ? null : blockStates.getLongArray("data").orElse(null);
        if (data == null) {
            Arrays.fill(cells, base, base + 4096, kinds[0]);
            return found;
        }
        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(n - 1));
        int perLong = 64 / bits;
        if (data.length != (4095 + perLong) / perLong) return found; // not a layout this knows; treated as empty
        int mask = (1 << bits) - 1;
        int at = base;
        int end = base + 4096;
        for (long word : data) {
            for (int k = 0; k < perLong && at < end; k++) {
                int id = (int) word & mask;
                word >>>= bits;
                cells[at++] = id < n ? kinds[id] : 0;
            }
        }
        return found;
    }

    private static boolean isAir(Tag state) {
        String s = state instanceof CompoundTag c ? c.getStringOr("Name", "") : state.asString().orElse("");
        return s.equals("minecraft:air") || s.equals("minecraft:cave_air") || s.equals("minecraft:void_air");
    }

    private static int stateLight(Tag tag) {
        Integer known = STATE_LIGHT.get(tag);
        if (known != null) return known;
        int kind = BlockState.CODEC.parse(NbtOps.INSTANCE, tag).resultOrPartial().map(ChunkRelight::describe).orElse(0);
        STATE_LIGHT.put(tag.copy(), kind);
        return kind;
    }

    private static int describe(BlockState state) {
        int closed = 0;
        if (state.canOcclude() && state.useShapeForLightOcclusion()) {
            for (Direction d : DIRS) {
                if (Shapes.faceShapeOccludes(Shapes.empty(), state.getFaceOcclusionShape(d))) closed |= 1 << d.ordinal();
            }
        }
        return Math.min(OPAQUE, state.getLightDampening()) | Math.min(15, state.getLightEmission()) << 4 | closed << 8;
    }

    private static boolean closed(int cell, Direction side) {
        return (cell >> 8 & 1 << side.ordinal()) != 0;
    }

    /** Fills the open columns with 15 and queues every such cell that touches a darker one. */
    private void sky() {
        int[] low = new int[256]; // lowest y of each column that the sky reaches directly
        for (int c = 0; c < 256; c++) {
            int y = height;
            int above = 0;
            while (y > 0) {
                int cell = cells[(y - 1) << 8 | c];
                if ((cell & 15) != 0 || closed(above, Direction.DOWN) || closed(cell, Direction.UP)) break;
                y--;
                light[y << 8 | c] = 15;
                above = cell;
            }
            low[c] = y;
        }
        for (int c = 0; c < 256; c++) {
            int x = c & 15, z = c >> 4;
            int edge = low[c] + 1; // the lowest open cell always looks down at something
            if (x > 0) edge = Math.max(edge, low[c - 1]);
            if (x < 15) edge = Math.max(edge, low[c + 1]);
            if (z > 0) edge = Math.max(edge, low[c - 16]);
            if (z < 15) edge = Math.max(edge, low[c + 16]);
            edge = Math.min(edge, height);
            for (int y = low[c]; y < edge; y++) push(y << 8 | c);
        }
    }

    private void push(int cell) {
        if (queued == queue.length) queue = Arrays.copyOf(queue, queue.length * 2);
        queue[queued++] = cell;
    }

    private void spread() {
        for (int head = 0; head < queued; head++) {
            int i = queue[head];
            int level = light[i];
            if (level <= 1) continue;
            int from = cells[i];
            int x = i & 15, z = i >> 4 & 15, y = i >> 8;
            if (y > 0) reach(i - 256, level, from, Direction.DOWN);
            if (y < height - 1) reach(i + 256, level, from, Direction.UP);
            if (z > 0) reach(i - 16, level, from, Direction.NORTH);
            if (z < 15) reach(i + 16, level, from, Direction.SOUTH);
            if (x > 0) reach(i - 1, level, from, Direction.WEST);
            if (x < 15) reach(i + 1, level, from, Direction.EAST);
        }
    }

    private void reach(int to, int level, int from, Direction d) {
        int cell = cells[to];
        int next = level - Math.max(1, cell & 15);
        if (next <= light[to]) return;
        if (closed(from, d) || closed(cell, d.getOpposite())) return;
        light[to] = (byte) next;
        push(to);
    }

    private void store(CompoundTag[] tags, String key, int count) {
        for (int s = 0; s < count; s++) {
            if (tags[s] == null) continue;
            int base = s * 4096;
            byte[] nibbles = null;
            for (int i = 0; i < 4096; i++) {
                int v = light[base + i];
                if (v == 0) continue;
                if (nibbles == null) nibbles = new byte[2048];
                nibbles[i >> 1] |= (byte) ((i & 1) == 0 ? v : v << 4);
            }
            if (nibbles != null) tags[s].putByteArray(key, nibbles);
        }
    }
}
