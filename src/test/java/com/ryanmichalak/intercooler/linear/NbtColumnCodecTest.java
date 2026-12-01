package com.ryanmichalak.intercooler.linear;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.InflaterInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NbtColumnCodecTest {

    /** Builds a small synthetic chunk shaped like a 26.x chunk. */
    static byte[] syntheticChunk(Random rnd, int sections) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        DataOutputStream o = new DataOutputStream(bos);
        o.writeByte(10); o.writeUTF("");
        o.writeByte(3); o.writeUTF("DataVersion"); o.writeInt(4700);
        o.writeByte(8); o.writeUTF("Status"); o.writeUTF("minecraft:full");
        o.writeByte(1); o.writeUTF("isLightOn"); o.writeByte(1);
        o.writeByte(9); o.writeUTF("sections"); o.writeByte(10); o.writeInt(sections);
        for (int s = 0; s < sections; s++) {
            o.writeByte(1); o.writeUTF("Y"); o.writeByte(s - 4);
            o.writeByte(10); o.writeUTF("block_states");
            int pal = 1 + rnd.nextInt(s % 3 == 0 ? 1 : 40);
            o.writeByte(9); o.writeUTF("palette"); o.writeByte(10); o.writeInt(pal);
            for (int p = 0; p < pal; p++) {
                o.writeByte(8); o.writeUTF("Name"); o.writeUTF("minecraft:block_" + rnd.nextInt(50));
                if (rnd.nextBoolean()) {
                    o.writeByte(10); o.writeUTF("Properties");
                    o.writeByte(8); o.writeUTF("axis"); o.writeUTF("y");
                    o.writeByte(0);
                }
                o.writeByte(0);
            }
            if (pal > 1) {
                int bits = NbtColumnCodec.packedBits(pal, 4);
                int per = 64 / bits;
                int longs = (4096 + per - 1) / per;
                o.writeByte(12); o.writeUTF("data"); o.writeInt(longs);
                int idx = 0;
                for (int l = 0; l < longs; l++) {
                    long v = 0;
                    for (int j = 0; j < per && idx < 4096; j++, idx++) {
                        v |= ((long) rnd.nextInt(pal)) << (j * bits);
                    }
                    o.writeLong(v);
                }
            }
            o.writeByte(0);
            o.writeByte(10); o.writeUTF("biomes");
            o.writeByte(9); o.writeUTF("palette"); o.writeByte(8); o.writeInt(2);
            o.writeUTF("minecraft:plains"); o.writeUTF("minecraft:forest");
            o.writeByte(12); o.writeUTF("data"); o.writeInt(1); o.writeLong(rnd.nextLong());
            o.writeByte(0);
            if (rnd.nextBoolean()) {
                o.writeByte(7); o.writeUTF("SkyLight"); o.writeInt(2048);
                byte[] light = new byte[2048]; rnd.nextBytes(light); o.write(light);
            }
            o.writeByte(7); o.writeUTF("BlockLight"); o.writeInt(17);
            o.write(new byte[17]);
            o.writeByte(0);
        }
        o.writeByte(11); o.writeUTF("ints"); o.writeInt(3); o.writeInt(1); o.writeInt(2); o.writeInt(3);
        o.writeByte(6); o.writeUTF("d"); o.writeDouble(rnd.nextDouble());
        o.writeByte(9); o.writeUTF("empty"); o.writeByte(0); o.writeInt(0);
        o.writeByte(0);
        return bos.toByteArray();
    }

    static void roundTrip(byte[][] chunks) throws IOException {
        int[] off = new int[chunks.length];
        int[] len = new int[chunks.length];
        boolean[] present = new boolean[chunks.length];
        for (int i = 0; i < chunks.length; i++) {
            len[i] = chunks[i] == null ? 0 : chunks[i].length;
            present[i] = len[i] > 0;
        }
        byte[] blob = NbtColumnCodec.encode(chunks, off, len);
        byte[][] back = NbtColumnCodec.decode(blob, present);
        for (int i = 0; i < chunks.length; i++) {
            if (present[i]) assertArrayEquals(chunks[i], back[i], "chunk " + i);
        }
    }

    @Test
    void syntheticRoundTripIsByteExact() throws IOException {
        Random rnd = new Random(42);
        byte[][] chunks = new byte[64][];
        for (int i = 0; i < chunks.length; i++) {
            if (i % 7 == 3) continue;
            chunks[i] = syntheticChunk(rnd, 1 + rnd.nextInt(12));
        }
        roundTrip(chunks);
    }

    @Test
    void rejectsTruncatedNbt() throws IOException {
        byte[] c = syntheticChunk(new Random(1), 3);
        byte[][] chunks = {java.util.Arrays.copyOf(c, c.length - 5)};
        boolean threw = false;
        try {
            NbtColumnCodec.encode(chunks, new int[1], new int[]{chunks[0].length});
        } catch (IOException expected) {
            threw = true;
        }
        assertTrue(threw);
    }

    /**
     * Optional: round trips every chunk of a real Anvil world when
     * INTERCOOLER_STUDY_WORLD points at a region folder, and prints sizes.
     */
    @Test
    void realWorldRoundTrip() throws IOException {
        String dir = System.getenv("INTERCOOLER_STUDY_WORLD");
        Assumptions.assumeTrue(dir != null && Files.isDirectory(Path.of(dir)));
        long raw = 0, column = 0, z22Linear = 0, z22Column = 0;
        try (Stream<Path> files = Files.list(Path.of(dir))) {
            for (Path mca : files.filter(p -> p.toString().endsWith(".mca")).sorted().toList()) {
                byte[][] chunks = readAnvil(mca);
                roundTrip(chunks);
                int[] off = new int[1024];
                int[] len = new int[1024];
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                for (int i = 0; i < 1024; i++) {
                    len[i] = chunks[i] == null ? 0 : chunks[i].length;
                    if (chunks[i] != null) body.write(chunks[i]);
                }
                byte[] blob = NbtColumnCodec.encode(chunks, off, len);
                byte[] b = body.toByteArray();
                raw += b.length;
                column += blob.length;
                z22Linear += compressedSize(b, 22);
                z22Column += compressedSize(blob, 22);
                System.out.printf("%s raw=%d linearZ22=%d columnZ22=%d%n", mca.getFileName(), b.length,
                        compressedSize(b, 22), compressedSize(blob, 22));
            }
        }
        System.out.printf("TOTAL raw=%d column=%d linearZ22=%d columnZ22=%d gain=%.3fx%n",
                raw, column, z22Linear, z22Column, (double) z22Linear / z22Column);
    }

    static long compressedSize(byte[] src, int level) {
        byte[] dst = new byte[(int) ZstdSupport.compressBound(src.length)];
        return ZstdSupport.compressStream(dst, 0, dst.length, src, 0, src.length, level);
    }

    static byte[][] readAnvil(Path mca) throws IOException {
        byte[] data = Files.readAllBytes(mca);
        byte[][] out = new byte[1024][];
        ByteBuffer bb = ByteBuffer.wrap(data);
        for (int i = 0; i < 1024; i++) {
            int loc = bb.getInt(i * 4);
            int sector = loc >>> 8;
            if (sector == 0) continue;
            int o = sector * 4096;
            int length = bb.getInt(o);
            int type = data[o + 4];
            if (type != 2) continue;
            try (InflaterInputStream in = new InflaterInputStream(
                    new java.io.ByteArrayInputStream(data, o + 5, length - 1))) {
                out[i] = in.readAllBytes();
            }
        }
        return out;
    }
}
