package com.ryanmichalak.intercooler.linear;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lossless, byte-exact "column split" transform for a whole region's chunk NBT.
 *
 * <p>Every chunk is walked as raw NBT bytes (no Minecraft classes involved).
 * Values are routed into separate streams keyed by their tag path and type, so
 * all block-state arrays sit next to each other, all light arrays next to each
 * other, and so on. Three extra transforms make the streams easier to compress:
 * <ul>
 *   <li>bit-packed {@code block_states/data} and {@code biomes/data} long arrays
 *       are unpacked to one byte (or two) per entry,</li>
 *   <li>2048-byte {@code SkyLight}/{@code BlockLight} nibble arrays are unpacked
 *       to one byte per entry,</li>
 *   <li>block-state palette entries are interned in a region-wide table, so each
 *       section stores only small ids.</li>
 * </ul>
 * The output is the concatenation of all streams and is then compressed in one
 * solid frame by the cold tier. {@link #decode} rebuilds the original bytes
 * exactly; callers verify that with a full round trip before using the result.
 *
 * <p>Stream ids are assigned in first-use order while walking, and the decoder
 * walks in the same order, so only the stream lengths need to be stored.
 */
public final class NbtColumnCodec {

    private NbtColumnCodec() {}

    static final int MAGIC = 0x49434331; // "ICC1"

    private static final byte TAG_END = 0, TAG_BYTE = 1, TAG_SHORT = 2, TAG_INT = 3, TAG_LONG = 4,
            TAG_FLOAT = 5, TAG_DOUBLE = 6, TAG_BYTE_ARRAY = 7, TAG_STRING = 8, TAG_LIST = 9,
            TAG_COMPOUND = 10, TAG_INT_ARRAY = 11, TAG_LONG_ARRAY = 12;

    private static final int MAX_DEPTH = 512;

    // Stream "kinds" used as part of the stream key.
    private static final int K_VALUE = 0, K_STRLEN = 1, K_NIBBLE = 2, K_U8 = 3, K_U16 = 4, K_PALID = 5,
            K_ARRAY = 6;

    private static final byte[] NAME_PALETTE = ascii("palette");
    private static final byte[] NAME_DATA = ascii("data");
    private static final byte[] NAME_BLOCK_STATES = ascii("block_states");
    private static final byte[] NAME_BIOMES = ascii("biomes");
    private static final byte[] NAME_SKYLIGHT = ascii("SkyLight");
    private static final byte[] NAME_BLOCKLIGHT = ascii("BlockLight");

    private static byte[] ascii(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    // ---------------------------------------------------------------------
    // Growable buffer
    // ---------------------------------------------------------------------

    static final class Buf {
        byte[] a;
        int n;
        int p; // read position (decoder)

        Buf(int cap) { a = new byte[Math.max(16, cap)]; }

        Buf(byte[] src, int off, int len) {
            a = Arrays.copyOfRange(src, off, off + len);
            n = len;
        }

        void ensure(int extra) {
            if (n + extra > a.length) {
                a = Arrays.copyOf(a, Math.max(a.length * 2, n + extra));
            }
        }

        void put(int b) { ensure(1); a[n++] = (byte) b; }

        void put(byte[] src, int off, int len) {
            ensure(len);
            System.arraycopy(src, off, a, n, len);
            n += len;
        }

        void varint(int v) {
            ensure(5);
            while ((v & ~0x7F) != 0) {
                a[n++] = (byte) ((v & 0x7F) | 0x80);
                v >>>= 7;
            }
            a[n++] = (byte) v;
        }

        int get() throws IOException {
            if (p >= n) throw new IOException("column stream underflow");
            return a[p++] & 0xFF;
        }

        void get(byte[] dst, int off, int len) throws IOException {
            if (p + len > n) throw new IOException("column stream underflow");
            System.arraycopy(a, p, dst, off, len);
            p += len;
        }

        int readVarint() throws IOException {
            int v = 0, shift = 0;
            while (true) {
                int b = get();
                v |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return v;
                shift += 7;
                if (shift > 28) throw new IOException("bad varint");
            }
        }
    }

    // ---------------------------------------------------------------------
    // Path trie -> stream ids
    // ---------------------------------------------------------------------

    private static final class PathNode {
        final HashMap<NameKey, PathNode> children = new HashMap<>();
        PathNode listChild;
        boolean classified;
        int compoundKind;
        boolean lightArray, paletteList, paletteCount, packedData;
        final int[] streams = new int[13 * 8];

        PathNode() { Arrays.fill(streams, -1); }

        PathNode child(byte[] name, int off, int len) {
            NameKey key = new NameKey(name, off, len);
            PathNode c = children.get(key);
            if (c == null) {
                c = new PathNode();
                children.put(key.copy(), c);
            }
            return c;
        }

        PathNode list() {
            if (listChild == null) listChild = new PathNode();
            return listChild;
        }
    }

    private static final class NameKey {
        final byte[] a; final int off; final int len; final int hash;

        NameKey(byte[] a, int off, int len) {
            this.a = a; this.off = off; this.len = len;
            int h = 1;
            for (int i = 0; i < len; i++) h = 31 * h + a[off + i];
            this.hash = h;
        }

        NameKey copy() { return new NameKey(Arrays.copyOfRange(a, off, off + len), 0, len); }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object o) {
            if (!(o instanceof NameKey k) || k.len != len || k.hash != hash) return false;
            return Arrays.equals(a, off, off + len, k.a, k.off, k.off + len);
        }
    }

    /** Shared state for one encode or decode pass. */
    private static final class Ctx {
        final List<Buf> streams = new ArrayList<>();
        final Buf struct = new Buf(1 << 16);
        final Buf names = new Buf(1 << 12);
        final Buf palTable = new Buf(1 << 14);
        final PathNode root = new PathNode();
        // name interning
        final HashMap<NameKey, Integer> nameIds = new HashMap<>();
        final List<byte[]> nameList = new ArrayList<>();
        // palette interning
        final HashMap<NameKey, Integer> palIds = new HashMap<>();
        final List<byte[]> palList = new ArrayList<>();
        // decode side: stream contents in id order
        Buf[] decodeStreams;

        Buf stream(PathNode node, int type, int kind) {
            int slot = type * 8 + kind;
            int id = node.streams[slot];
            if (id < 0) {
                id = streams.size();
                node.streams[slot] = id;
                if (decodeStreams != null) {
                    if (id >= decodeStreams.length) throw new IllegalStateException("stream id out of range");
                    streams.add(decodeStreams[id]);
                } else {
                    streams.add(new Buf(1 << 12));
                }
            }
            return streams.get(id);
        }
    }

    // ---------------------------------------------------------------------
    // Encode
    // ---------------------------------------------------------------------

    /**
     * Encodes the given chunks. {@code chunks[i]} may be null (absent chunk).
     * Returns the column blob, or throws if any chunk is not well-formed NBT.
     */
    public static byte[] encode(byte[][] chunks, int[] offsets, int[] lengths) throws IOException {
        Ctx ctx = new Ctx();
        int count = chunks.length;
        for (int i = 0; i < count; i++) {
            if (chunks[i] == null || lengths[i] == 0) continue;
            Reader r = new Reader(chunks[i], offsets[i], lengths[i]);
            int rootType = r.u8();
            ctx.struct.put(rootType);
            if (rootType != TAG_END) {
                encodeName(ctx, r);
                encodePayload(ctx, r, rootType, ctx.root, 0, null);
            }
            if (r.p != r.end) throw new IOException("trailing bytes in chunk " + i);
        }

        // Header first (small), then size the blob exactly once: no doubling buffer and no
        // final trimming copy, so encoding a tall region never holds 3-4 copies of its streams.
        Buf head = new Buf(64 + 5 * ctx.streams.size());
        putInt(head, MAGIC);
        head.varint(ctx.streams.size());
        head.varint(ctx.struct.n);
        head.varint(ctx.names.n);
        head.varint(ctx.palTable.n);
        for (Buf b : ctx.streams) head.varint(b.n);
        long total = (long) head.n + ctx.struct.n + ctx.names.n + ctx.palTable.n;
        for (Buf b : ctx.streams) total += b.n;
        if (total > Integer.MAX_VALUE - 16) throw new IOException("column blob too large");
        byte[] out = new byte[(int) total];
        int pos = 0;
        System.arraycopy(head.a, 0, out, pos, head.n); pos += head.n;
        System.arraycopy(ctx.struct.a, 0, out, pos, ctx.struct.n); pos += ctx.struct.n;
        ctx.struct.a = null;
        System.arraycopy(ctx.names.a, 0, out, pos, ctx.names.n); pos += ctx.names.n;
        System.arraycopy(ctx.palTable.a, 0, out, pos, ctx.palTable.n); pos += ctx.palTable.n;
        for (Buf b : ctx.streams) {
            System.arraycopy(b.a, 0, out, pos, b.n);
            pos += b.n;
            b.a = null; // let each stream go as soon as it is copied
        }
        return out;
    }

    private static void putInt(Buf b, int v) {
        b.put(v >>> 24); b.put(v >>> 16); b.put(v >>> 8); b.put(v);
    }

    private static final class Reader {
        final byte[] a; int p; final int end;

        Reader(byte[] a, int off, int len) {
            this.a = a; this.p = off; this.end = off + len;
        }

        void need(int k) throws IOException {
            if (k < 0 || p + k > end) throw new IOException("truncated NBT");
        }

        int u8() throws IOException { need(1); return a[p++] & 0xFF; }

        int u16() throws IOException { need(2); int v = ((a[p] & 0xFF) << 8) | (a[p + 1] & 0xFF); p += 2; return v; }

        int i32() throws IOException {
            need(4);
            int v = ((a[p] & 0xFF) << 24) | ((a[p + 1] & 0xFF) << 16) | ((a[p + 2] & 0xFF) << 8) | (a[p + 3] & 0xFF);
            p += 4;
            return v;
        }
    }

    private static void encodeName(Ctx ctx, Reader r) throws IOException {
        int len = r.u16();
        r.need(len);
        NameKey key = new NameKey(r.a, r.p, len);
        Integer id = ctx.nameIds.get(key);
        if (id == null) {
            id = ctx.nameList.size();
            byte[] copy = Arrays.copyOfRange(r.a, r.p, r.p + len);
            ctx.nameIds.put(new NameKey(copy, 0, len), id);
            ctx.nameList.add(copy);
            ctx.struct.varint(id);
            ctx.names.varint(len);
            ctx.names.put(copy, 0, len);
        } else {
            ctx.struct.varint(id);
        }
        r.p += len;
    }

    /** Info about the compound currently being walked, used for palette/data pairing. */
    private static final class CompoundInfo {
        final int kind; // 0 other, 1 block_states, 2 biomes
        int paletteSize = -1;
        CompoundInfo(int kind) { this.kind = kind; }
    }

    private static int compoundKind(byte[] a, int off, int len) {
        if (eq(a, off, len, NAME_BLOCK_STATES)) return 1;
        if (eq(a, off, len, NAME_BIOMES)) return 2;
        return 0;
    }

    private static boolean eq(byte[] a, int off, int len, byte[] lit) {
        return len == lit.length && Arrays.equals(a, off, off + len, lit, 0, lit.length);
    }

    private static void encodePayload(Ctx ctx, Reader r, int type, PathNode node, int depth,
                                      CompoundInfo parent) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("NBT too deep");
        switch (type) {
            case TAG_BYTE -> { r.need(1); ctx.stream(node, type, K_VALUE).put(r.a, r.p, 1); r.p += 1; }
            case TAG_SHORT -> { r.need(2); ctx.stream(node, type, K_VALUE).put(r.a, r.p, 2); r.p += 2; }
            case TAG_INT, TAG_FLOAT -> { r.need(4); ctx.stream(node, type, K_VALUE).put(r.a, r.p, 4); r.p += 4; }
            case TAG_LONG, TAG_DOUBLE -> { r.need(8); ctx.stream(node, type, K_VALUE).put(r.a, r.p, 8); r.p += 8; }
            case TAG_STRING -> {
                int len = r.u16();
                r.need(len);
                ctx.stream(node, type, K_STRLEN).varint(len);
                ctx.stream(node, type, K_VALUE).put(r.a, r.p, len);
                r.p += len;
            }
            case TAG_BYTE_ARRAY -> {
                int len = r.i32();
                r.need(len);
                ctx.struct.varint(len);
                if (len == 2048 && node.lightArray) {
                    Buf s = ctx.stream(node, type, K_NIBBLE);
                    s.ensure(4096);
                    for (int i = 0; i < 2048; i++) {
                        int b = r.a[r.p + i];
                        s.a[s.n++] = (byte) (b & 0x0F);
                        s.a[s.n++] = (byte) ((b >>> 4) & 0x0F);
                    }
                } else {
                    ctx.stream(node, type, K_VALUE).put(r.a, r.p, len);
                }
                r.p += len;
            }
            case TAG_INT_ARRAY -> {
                int len = r.i32();
                r.need(len * 4);
                ctx.struct.varint(len);
                ctx.stream(node, type, K_ARRAY).put(r.a, r.p, len * 4);
                r.p += len * 4;
            }
            case TAG_LONG_ARRAY -> {
                int len = r.i32();
                r.need(len * 8);
                ctx.struct.varint(len);
                if (node.packedData && parent != null && parent.kind != 0 && parent.paletteSize > 0) {
                    int entries = parent.kind == 1 ? 4096 : 64;
                    int minBits = parent.kind == 1 ? 4 : 1;
                    int bits = packedBits(parent.paletteSize, minBits);
                    if (bits > 0 && bits <= 16 && unpackable(r.a, r.p, len, bits, entries)) {
                        ctx.struct.put(1);
                        Buf s = bits <= 8 ? ctx.stream(node, type, K_U8) : ctx.stream(node, type, K_U16);
                        unpack(r.a, r.p, bits, entries, s, bits > 8);
                        r.p += len * 8;
                        return;
                    }
                }
                if (node.packedData) ctx.struct.put(0);
                ctx.stream(node, type, K_ARRAY).put(r.a, r.p, len * 8);
                r.p += len * 8;
            }
            case TAG_LIST -> {
                int elemType = r.u8();
                int count = r.i32();
                if (count < 0) throw new IOException("negative list length");
                ctx.struct.put(elemType);
                ctx.struct.varint(count);
                PathNode child = node.list();
                if (node.paletteList && elemType == TAG_COMPOUND) {
                    Buf ids = ctx.stream(node, TAG_LIST, K_PALID);
                    for (int i = 0; i < count; i++) {
                        int start = r.p;
                        skipPayload(r, TAG_COMPOUND, depth + 1);
                        int len = r.p - start;
                        NameKey key = new NameKey(r.a, start, len);
                        Integer id = ctx.palIds.get(key);
                        if (id == null) {
                            id = ctx.palList.size();
                            byte[] copy = Arrays.copyOfRange(r.a, start, start + len);
                            ctx.palIds.put(new NameKey(copy, 0, len), id);
                            ctx.palList.add(copy);
                            ctx.palTable.varint(len);
                            ctx.palTable.put(copy, 0, len);
                        }
                        ids.varint(id);
                    }
                } else {
                    for (int i = 0; i < count; i++) {
                        encodePayload(ctx, r, elemType, child, depth + 1, null);
                    }
                }
            }
            case TAG_COMPOUND -> {
                CompoundInfo info = new CompoundInfo(node.compoundKind);
                if (node.compoundKind != 0) {
                    // Minecraft writes "data" before "palette", so look ahead for the
                    // palette size and record it up front for the decoder.
                    info.paletteSize = scanPaletteSize(r, depth);
                    ctx.struct.varint(info.paletteSize + 1);
                }
                while (true) {
                    int t = r.u8();
                    ctx.struct.put(t);
                    if (t == TAG_END) break;
                    int nameLen = peekNameLen(r);
                    int nameOff = r.p + 2;
                    PathNode child = childFor(node, info, r.a, nameOff, nameLen);
                    encodeName(ctx, r);
                    encodePayload(ctx, r, t, child, depth + 1, info);
                }
            }
            default -> throw new IOException("unknown NBT tag type " + type);
        }
    }

    /** Returns the element count of the "palette" list in the compound starting at r.p, or -1. */
    private static int scanPaletteSize(Reader r, int depth) throws IOException {
        Reader s = new Reader(r.a, r.p, r.end - r.p);
        while (true) {
            int t = s.u8();
            if (t == TAG_END) return -1;
            int len = s.u16();
            s.need(len);
            boolean isPalette = eq(s.a, s.p, len, NAME_PALETTE);
            s.p += len;
            if (isPalette && t == TAG_LIST) {
                s.u8();
                int c = s.i32();
                return c < 0 ? -1 : c;
            }
            skipPayload(s, t, depth + 1);
        }
    }

    private static int peekNameLen(Reader r) throws IOException {
        r.need(2);
        return ((r.a[r.p] & 0xFF) << 8) | (r.a[r.p + 1] & 0xFF);
    }

    private static PathNode childFor(PathNode node, CompoundInfo info, byte[] a, int off, int len) {
        PathNode child = node.child(a, off, len);
        if (!child.classified) {
            child.classified = true;
            child.compoundKind = compoundKind(a, off, len);
            child.lightArray = eq(a, off, len, NAME_SKYLIGHT) || eq(a, off, len, NAME_BLOCKLIGHT);
            child.paletteList = eq(a, off, len, NAME_PALETTE) && node.compoundKind == 1;
            child.paletteCount = eq(a, off, len, NAME_PALETTE) && node.compoundKind != 0;
            child.packedData = eq(a, off, len, NAME_DATA) && node.compoundKind != 0;
        }
        return child;
    }

    private static void skipPayload(Reader r, int type, int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("NBT too deep");
        switch (type) {
            case TAG_BYTE -> { r.need(1); r.p += 1; }
            case TAG_SHORT -> { r.need(2); r.p += 2; }
            case TAG_INT, TAG_FLOAT -> { r.need(4); r.p += 4; }
            case TAG_LONG, TAG_DOUBLE -> { r.need(8); r.p += 8; }
            case TAG_STRING -> { int len = r.u16(); r.need(len); r.p += len; }
            case TAG_BYTE_ARRAY -> { int len = r.i32(); r.need(len); r.p += len; }
            case TAG_INT_ARRAY -> { int len = r.i32(); r.need(len * 4); r.p += len * 4; }
            case TAG_LONG_ARRAY -> { int len = r.i32(); r.need(len * 8); r.p += len * 8; }
            case TAG_LIST -> {
                int et = r.u8();
                int c = r.i32();
                if (c < 0) throw new IOException("negative list length");
                for (int i = 0; i < c; i++) skipPayload(r, et, depth + 1);
            }
            case TAG_COMPOUND -> {
                while (true) {
                    int t = r.u8();
                    if (t == TAG_END) break;
                    int len = r.u16();
                    r.need(len);
                    r.p += len;
                    skipPayload(r, t, depth + 1);
                }
            }
            default -> throw new IOException("unknown NBT tag type " + type);
        }
    }

    // ---------------------------------------------------------------------
    // Bit packing (Minecraft SimpleBitStorage layout: no entry spans two longs)
    // ---------------------------------------------------------------------

    static int packedBits(int paletteSize, int minBits) {
        if (paletteSize <= 1) return 0;
        int bits = 32 - Integer.numberOfLeadingZeros(paletteSize - 1);
        return Math.max(minBits, bits);
    }

    private static long readLong(byte[] a, int p) {
        return ((long) (a[p] & 0xFF) << 56) | ((long) (a[p + 1] & 0xFF) << 48) | ((long) (a[p + 2] & 0xFF) << 40)
                | ((long) (a[p + 3] & 0xFF) << 32) | ((long) (a[p + 4] & 0xFF) << 24) | ((long) (a[p + 5] & 0xFF) << 16)
                | ((long) (a[p + 6] & 0xFF) << 8) | ((long) (a[p + 7] & 0xFF));
    }

    private static void writeLong(byte[] a, int p, long v) {
        for (int i = 7; i >= 0; i--) { a[p + i] = (byte) v; v >>>= 8; }
    }

    /** True if the array is exactly the canonical packing of {@code entries} values. */
    private static boolean unpackable(byte[] a, int off, int longs, int bits, int entries) {
        int per = 64 / bits;
        if (longs != (entries + per - 1) / per) return false;
        long usedMask = per * bits == 64 ? -1L : (1L << (per * bits)) - 1;
        int lastCount = entries - (longs - 1) * per;
        long lastMask = lastCount * bits == 64 ? -1L : (1L << (lastCount * bits)) - 1;
        for (int i = 0; i < longs; i++) {
            long v = readLong(a, off + i * 8);
            long mask = i == longs - 1 ? lastMask : usedMask;
            if ((v & ~mask) != 0) return false; // padding bits must be zero to round trip
        }
        return true;
    }

    private static void unpack(byte[] a, int off, int bits, int entries, Buf out, boolean wide) {
        int per = 64 / bits;
        long mask = (1L << bits) - 1;
        out.ensure(entries * (wide ? 2 : 1));
        int idx = 0;
        for (int li = 0; idx < entries; li++) {
            long v = readLong(a, off + li * 8);
            for (int j = 0; j < per && idx < entries; j++, idx++) {
                int val = (int) ((v >>> (j * bits)) & mask);
                if (wide) {
                    out.a[out.n++] = (byte) (val >>> 8);
                }
                out.a[out.n++] = (byte) val;
            }
        }
    }

    private static void repack(Buf in, int bits, int entries, int longs, Buf out, boolean wide) throws IOException {
        int per = 64 / bits;
        out.ensure(longs * 8);
        int idx = 0;
        for (int li = 0; li < longs; li++) {
            long v = 0;
            for (int j = 0; j < per && idx < entries; j++, idx++) {
                int val = wide ? (in.get() << 8) | in.get() : in.get();
                if (val >>> bits != 0) throw new IOException("unpacked value out of range");
                v |= ((long) val) << (j * bits);
            }
            writeLong(out.a, out.n, v);
            out.n += 8;
        }
    }

    // ---------------------------------------------------------------------
    // Decode
    // ---------------------------------------------------------------------

    /**
     * Decodes a column blob into {@code chunkCount} chunk byte arrays in the same
     * order they were encoded. {@code present[i]} says which slots were encoded.
     */
    public static byte[][] decode(byte[] blob, boolean[] present) throws IOException {
        byte[][] out = new byte[present.length][];
        decode(blob, 0, blob.length, present, (i, a, n) -> out[i] = Arrays.copyOf(a, n));
        return out;
    }

    /** Receives each decoded chunk. {@code a} is a scratch buffer reused for the next chunk. */
    @FunctionalInterface
    public interface ChunkSink {
        void accept(int index, byte[] a, int n) throws IOException;
    }

    /**
     * Streaming decode of the column blob in {@code blob[off, off+len)}: chunks are handed
     * to {@code sink} one at a time instead of being collected, so verifying or unpacking a
     * tall region never needs a second full copy of it.
     */
    public static void decode(byte[] blob, int off, int len, boolean[] present, ChunkSink sink) throws IOException {
        Buf in = slice(blob, off, len);
        int magic = (in.get() << 24) | (in.get() << 16) | (in.get() << 8) | in.get();
        if (magic != MAGIC) throw new IOException("bad column blob magic");
        int streamCount = in.readVarint();
        int structLen = in.readVarint();
        int namesLen = in.readVarint();
        int palLen = in.readVarint();
        if (streamCount < 0 || streamCount > 1 << 20) throw new IOException("bad stream count");
        int[] lens = new int[streamCount];
        for (int i = 0; i < streamCount; i++) lens[i] = in.readVarint();
        int pos = in.p;
        int end = off + len;
        Ctx ctx = new Ctx();
        Buf struct = slice(blob, pos, structLen); pos += structLen;
        Buf names = slice(blob, pos, namesLen); pos += namesLen;
        Buf pal = slice(blob, pos, palLen); pos += palLen;
        ctx.decodeStreams = new Buf[streamCount];
        for (int i = 0; i < streamCount; i++) {
            ctx.decodeStreams[i] = slice(blob, pos, lens[i]);
            pos += lens[i];
        }
        if (pos != end) throw new IOException("column blob length mismatch");

        Dec d = new Dec(ctx, struct, names, pal);
        Buf chunk = new Buf(1 << 18);
        for (int i = 0; i < present.length; i++) {
            if (!present[i]) continue;
            chunk.n = 0;
            int rootType = struct.get();
            chunk.put(rootType);
            if (rootType != TAG_END) {
                d.name(chunk, false);
                d.payload(chunk, rootType, ctx.root, 0, null);
            }
            sink.accept(i, chunk.a, chunk.n);
        }
        if (struct.p != struct.n) throw new IOException("unused structure bytes");
    }

    private static Buf slice(byte[] a, int off, int len) throws IOException {
        if (len < 0 || off + len > a.length) throw new IOException("column blob truncated");
        Buf b = new Buf(1);
        b.a = a;
        b.p = off;
        b.n = off + len;
        return b;
    }

    private static final class Dec {
        final Ctx ctx; final Buf struct; final Buf names; final Buf pal;
        final Buf tmp = new Buf(1 << 15);

        Dec(Ctx ctx, Buf struct, Buf names, Buf pal) {
            this.ctx = ctx; this.struct = struct; this.names = names; this.pal = pal;
        }

        /** Reads a name id, writes u16 length + bytes to out, returns the name. */
        byte[] name(Buf out, boolean unused) throws IOException {
            int id = struct.readVarint();
            byte[] nm;
            if (id == ctx.nameList.size()) {
                int len = names.readVarint();
                nm = new byte[len];
                names.get(nm, 0, len);
                ctx.nameList.add(nm);
            } else if (id < ctx.nameList.size()) {
                nm = ctx.nameList.get(id);
            } else {
                throw new IOException("bad name id");
            }
            out.put(nm.length >>> 8);
            out.put(nm.length);
            out.put(nm, 0, nm.length);
            return nm;
        }

        void copy(Buf src, Buf out, int len) throws IOException {
            if (src.p + len > src.n) throw new IOException("column stream underflow");
            out.put(src.a, src.p, len);
            src.p += len;
        }

        void payload(Buf out, int type, PathNode node, int depth, CompoundInfo parent) throws IOException {
            if (depth > MAX_DEPTH) throw new IOException("NBT too deep");
            switch (type) {
                case TAG_BYTE -> copy(ctx.stream(node, type, K_VALUE), out, 1);
                case TAG_SHORT -> copy(ctx.stream(node, type, K_VALUE), out, 2);
                case TAG_INT, TAG_FLOAT -> copy(ctx.stream(node, type, K_VALUE), out, 4);
                case TAG_LONG, TAG_DOUBLE -> copy(ctx.stream(node, type, K_VALUE), out, 8);
                case TAG_STRING -> {
                    int len = ctx.stream(node, type, K_STRLEN).readVarint();
                    out.put(len >>> 8);
                    out.put(len);
                    copy(ctx.stream(node, type, K_VALUE), out, len);
                }
                case TAG_BYTE_ARRAY -> {
                    int len = struct.readVarint();
                    putI32(out, len);
                    if (len == 2048 && node.lightArray) {
                        Buf s = ctx.stream(node, type, K_NIBBLE);
                        if (s.p + 4096 > s.n) throw new IOException("column stream underflow");
                        out.ensure(2048);
                        for (int i = 0; i < 2048; i++) {
                            int lo = s.a[s.p++] & 0x0F;
                            int hi = s.a[s.p++] & 0x0F;
                            out.a[out.n++] = (byte) (lo | (hi << 4));
                        }
                    } else {
                        copy(ctx.stream(node, type, K_VALUE), out, len);
                    }
                }
                case TAG_INT_ARRAY -> {
                    int len = struct.readVarint();
                    putI32(out, len);
                    copy(ctx.stream(node, type, K_ARRAY), out, len * 4);
                }
                case TAG_LONG_ARRAY -> {
                    int len = struct.readVarint();
                    putI32(out, len);
                    if (node.packedData) {
                        int flag = struct.get();
                        if (flag == 1) {
                            if (parent == null || parent.kind == 0 || parent.paletteSize <= 0) {
                                throw new IOException("packed data without palette");
                            }
                            int entries = parent.kind == 1 ? 4096 : 64;
                            int minBits = parent.kind == 1 ? 4 : 1;
                            int bits = packedBits(parent.paletteSize, minBits);
                            boolean wide = bits > 8;
                            Buf s = wide ? ctx.stream(node, type, K_U16) : ctx.stream(node, type, K_U8);
                            repack(s, bits, entries, len, out, wide);
                            return;
                        }
                    }
                    copy(ctx.stream(node, type, K_ARRAY), out, len * 8);
                }
                case TAG_LIST -> {
                    int elemType = struct.get();
                    int count = struct.readVarint();
                    out.put(elemType);
                    putI32(out, count);
                    PathNode child = node.list();
                    if (node.paletteList && elemType == TAG_COMPOUND) {
                        Buf ids = ctx.stream(node, TAG_LIST, K_PALID);
                        for (int i = 0; i < count; i++) {
                            int id = ids.readVarint();
                            byte[] entry;
                            if (id == ctx.palList.size()) {
                                int len = pal.readVarint();
                                entry = new byte[len];
                                pal.get(entry, 0, len);
                                ctx.palList.add(entry);
                            } else if (id < ctx.palList.size()) {
                                entry = ctx.palList.get(id);
                            } else {
                                throw new IOException("bad palette id");
                            }
                            out.put(entry, 0, entry.length);
                        }
                    } else {
                        for (int i = 0; i < count; i++) payload(out, elemType, child, depth + 1, null);
                    }
                    }
                case TAG_COMPOUND -> {
                    CompoundInfo info = new CompoundInfo(node.compoundKind);
                    if (node.compoundKind != 0) {
                        info.paletteSize = struct.readVarint() - 1;
                    }
                    while (true) {
                        int t = struct.get();
                        out.put(t);
                        if (t == TAG_END) break;
                        int start = out.n;
                        byte[] nm = name(out, false);
                        PathNode child = childFor(node, info, nm, 0, nm.length);
                        payload(out, t, child, depth + 1, info);
                    }
                }
                default -> throw new IOException("unknown NBT tag type " + type);
            }
        }
    }

    private static void putI32(Buf out, int v) {
        out.put(v >>> 24); out.put(v >>> 16); out.put(v >>> 8); out.put(v);
    }
}
