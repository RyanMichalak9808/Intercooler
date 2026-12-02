package com.ryanmichalak.intercooler.linear;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Random;

/**
 * Builds synthetic regions shaped like Terrain Diffusion's tall worlds (up to 156 sections
 * per chunk at scale 6): solid stone and deepslate with ores and cave pockets below a
 * rolling surface, a few mixed surface sections, then air with full sky light above.
 * Used by the cold-tier memory tests and the cold benchmark.
 */
final class TallRegionData {

    private TallRegionData() {}

    private static final String[] DEEP = {"minecraft:deepslate", "minecraft:deepslate_iron_ore",
            "minecraft:deepslate_redstone_ore", "minecraft:cave_air", "minecraft:tuff", "minecraft:deepslate_diamond_ore"};
    private static final String[] STONE = {"minecraft:stone", "minecraft:coal_ore", "minecraft:iron_ore",
            "minecraft:cave_air", "minecraft:andesite", "minecraft:granite", "minecraft:copper_ore", "minecraft:gravel"};
    private static final String[] SURFACE = {"minecraft:stone", "minecraft:dirt", "minecraft:grass_block",
            "minecraft:air", "minecraft:short_grass", "minecraft:oak_log", "minecraft:oak_leaves", "minecraft:snow",
            "minecraft:water", "minecraft:spruce_leaves", "minecraft:coarse_dirt", "minecraft:podzol"};

    /** Standard linear body (8 KiB header + chunk bytes) for {@code chunks} chunks of {@code sections} sections. */
    static byte[] body(int chunks, int sections, long seed) throws IOException {
        byte[][] data = new byte[IcRegionCodec.CHUNKS][];
        long total = IcRegionCodec.INNER_HEADER_SIZE;
        for (int i = 0; i < chunks && i < IcRegionCodec.CHUNKS; i++) {
            data[i] = chunk(i & 31, i >> 5, sections, seed);
            total += data[i].length;
        }
        byte[] body = new byte[(int) total];
        ByteBuffer hdr = ByteBuffer.wrap(body, 0, IcRegionCodec.INNER_HEADER_SIZE);
        int pos = IcRegionCodec.INNER_HEADER_SIZE;
        for (int i = 0; i < IcRegionCodec.CHUNKS; i++) {
            int len = data[i] == null ? 0 : data[i].length;
            hdr.putInt(len);
            hdr.putInt(len == 0 ? 0 : 1_700_000_000 + i);
            if (len > 0) {
                System.arraycopy(data[i], 0, body, pos, len);
                pos += len;
            }
        }
        return body;
    }

    static byte[] chunk(int cx, int cz, int sections, long seed) throws IOException {
        Random rnd = new Random(seed * 31 + cx * 1_000_003L + cz);
        int surfaceSection = (int) (sections * 0.62 + 6 * Math.sin(cx * 0.21) + 5 * Math.cos(cz * 0.17));
        ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
        DataOutputStream o = new DataOutputStream(bos);
        o.writeByte(10); o.writeUTF("");
        o.writeByte(3); o.writeUTF("DataVersion"); o.writeInt(4671);
        o.writeByte(3); o.writeUTF("xPos"); o.writeInt(cx);
        o.writeByte(3); o.writeUTF("zPos"); o.writeInt(cz);
        o.writeByte(3); o.writeUTF("yPos"); o.writeInt(-4);
        o.writeByte(8); o.writeUTF("Status"); o.writeUTF("minecraft:full");
        o.writeByte(4); o.writeUTF("LastUpdate"); o.writeLong(123456L + cx);
        o.writeByte(4); o.writeUTF("InhabitedTime"); o.writeLong(0L);
        o.writeByte(1); o.writeUTF("isLightOn"); o.writeByte(1);
        o.writeByte(9); o.writeUTF("sections"); o.writeByte(10); o.writeInt(sections);
        for (int s = 0; s < sections; s++) {
            o.writeByte(1); o.writeUTF("Y"); o.writeByte((byte) (s - 4));
            o.writeByte(10); o.writeUTF("block_states");
            String[] pal;
            double fill; // share of non-base blocks
            if (s > surfaceSection) { pal = new String[]{"minecraft:air"}; fill = 0; }
            else if (s == surfaceSection || s == surfaceSection - 1) { pal = SURFACE; fill = 0.5; }
            else if (s < sections / 5) { pal = DEEP; fill = 0.04; }
            else { pal = STONE; fill = 0.05; }
            int palSize = pal.length == 1 ? 1 : 2 + rnd.nextInt(pal.length - 1);
            o.writeByte(9); o.writeUTF("palette"); o.writeByte(10); o.writeInt(palSize);
            for (int p = 0; p < palSize; p++) {
                o.writeByte(8); o.writeUTF("Name"); o.writeUTF(pal[p]);
                if (pal[p].endsWith("_log")) {
                    o.writeByte(10); o.writeUTF("Properties");
                    o.writeByte(8); o.writeUTF("axis"); o.writeUTF("y");
                    o.writeByte(0);
                }
                o.writeByte(0);
            }
            if (palSize > 1) {
                int bits = NbtColumnCodec.packedBits(palSize, 4);
                int per = 64 / bits;
                int longs = (4096 + per - 1) / per;
                o.writeByte(12); o.writeUTF("data"); o.writeInt(longs);
                int idx = 0;
                int run = 0, cur = 0;
                for (int l = 0; l < longs; l++) {
                    long v = 0;
                    for (int j = 0; j < per && idx < 4096; j++, idx++) {
                        if (run-- <= 0) {
                            cur = rnd.nextDouble() < fill ? 1 + rnd.nextInt(palSize - 1) : 0;
                            run = cur == 0 ? 8 + rnd.nextInt(60) : 1 + rnd.nextInt(5);
                        }
                        v |= ((long) cur) << (j * bits);
                    }
                    o.writeLong(v);
                }
            }
            o.writeByte(0);
            o.writeByte(10); o.writeUTF("biomes");
            o.writeByte(9); o.writeUTF("palette"); o.writeByte(8); o.writeInt(1);
            o.writeUTF(s < surfaceSection - 3 ? "minecraft:dripstone_caves" : "minecraft:windswept_hills");
            o.writeByte(0);
            if (s >= surfaceSection - 1) {
                byte[] light = new byte[2048];
                if (s > surfaceSection + 1) {
                    java.util.Arrays.fill(light, (byte) 0xFF);
                } else {
                    for (int k = 0; k < light.length; k++) light[k] = (byte) (rnd.nextInt(4) == 0 ? 0x00 : 0xFF);
                }
                o.writeByte(7); o.writeUTF("SkyLight"); o.writeInt(2048); o.write(light);
            }
            if (s < surfaceSection && rnd.nextInt(6) == 0) {
                byte[] light = new byte[2048];
                for (int k = rnd.nextInt(2048), n = 0; n < 200; n++, k = (k + 1) & 2047) light[k] = (byte) 0x9A;
                o.writeByte(7); o.writeUTF("BlockLight"); o.writeInt(2048); o.write(light);
            }
            o.writeByte(0);
        }
        o.writeByte(9); o.writeUTF("block_entities"); o.writeByte(0); o.writeInt(0);
        o.writeByte(10); o.writeUTF("Heightmaps");
        for (String hm : new String[]{"MOTION_BLOCKING", "WORLD_SURFACE"}) {
            o.writeByte(12); o.writeUTF(hm); o.writeInt(37);
            for (int k = 0; k < 37; k++) o.writeLong(rnd.nextLong() & 0x7FFF_FFFF_FFFFL);
        }
        o.writeByte(0);
        o.writeByte(0);
        return bos.toByteArray();
    }
}
