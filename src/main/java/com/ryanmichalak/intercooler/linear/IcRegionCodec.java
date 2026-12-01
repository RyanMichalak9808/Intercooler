package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;

/**
 * The Intercooler region payload (stored inside the familiar .linear outer
 * header/footer, with header version {@link #IC_VERSION}).
 *
 * <pre>
 * u8   tier            0 = hot, 1 = cold
 * u8   flags           bit0 = segment has light stripped
 * i32  dictId          0 = no dictionary for frames
 * u8   dictEmbedded    1 = dictionary bytes follow
 *   [i32 len, bytes]   only when embedded
 * 1024 x chunk entry:
 *   u8 location        0 none, 1 in segment, 2 own frame
 *   if != 0: i32 rawLen, i32 timestamp
 *   if == 2: i32 frameLen
 * u8   segmentCodec    0 none, 1 zstd(column blob), 2 zstd(raw concatenation)
 *   if != 0: i32 rawLen, i32 segmentLen, segment bytes =
 *            128-byte member bitmap, i32 raw size per member, zstd frame
 *            (members can be a superset of the chunks still served from it)
 * frames, concatenated in chunk order
 * </pre>
 *
 * <p>Hot writes only ever compress the chunks that changed (each as its own
 * small zstd frame with a shared dictionary). The compressed cold segment from
 * the last deep recompression is carried over byte for byte, so a hot flush
 * never recompresses a whole region.
 */
public final class IcRegionCodec {

    private IcRegionCodec() {}

    public static final byte IC_VERSION = (byte) 0x49; // 'I'
    static final int CHUNKS = 1024;
    static final int INNER_HEADER_SIZE = CHUNKS * 8;

    static final int LOC_NONE = 0, LOC_SEGMENT = 1, LOC_FRAME = 2;
    static final int SEG_NONE = 0, SEG_ZSTD_COLUMN = 1, SEG_ZSTD_RAW = 2;
    public static final int TIER_HOT = 0, TIER_COLD = 1;

    /** A compressed cold segment carried verbatim between flushes. */
    public record Segment(int codec, byte[] bytes, int rawLen, boolean lightStripped) {}

    /** Result of decoding a payload. */
    public static final class Decoded {
        public byte[] body;                 // standard linear body: 8 KiB header + chunk bytes
        public byte[][] frames = new byte[CHUNKS][];
        public BitSet inSegment = new BitSet(CHUNKS);
        @Nullable public Segment segment;
        @Nullable public IcDictionaries.Dict dict;
        public int tier;
    }

    // ---------------------------------------------------------------------
    // Decode
    // ---------------------------------------------------------------------

    public static Decoded decode(byte[] payload, int length) throws IOException {
        ByteBuffer in = ByteBuffer.wrap(payload, 0, length);
        try {
            Decoded d = new Decoded();
            d.tier = in.get() & 0xFF;
            int flags = in.get() & 0xFF;
            int dictId = in.getInt();
            boolean embedded = in.get() != 0;
            if (embedded) {
                int len = in.getInt();
                if (len <= 0 || len > in.remaining()) throw new IOException("bad embedded dictionary length");
                byte[] dict = new byte[len];
                in.get(dict);
                d.dict = IcDictionaries.registerEmbedded(dict);
                if (d.dict.id() != dictId) throw new IOException("embedded dictionary id mismatch");
            } else if (dictId != 0) {
                d.dict = IcDictionaries.byId(dictId);
                if (d.dict == null) {
                    throw new IOException("region needs zstd dictionary " + Integer.toHexString(dictId)
                            + " which this Intercooler build does not have");
                }
            }

            int[] loc = new int[CHUNKS];
            int[] raw = new int[CHUNKS];
            int[] ts = new int[CHUNKS];
            int[] frameLen = new int[CHUNKS];
            long total = 0;
            for (int i = 0; i < CHUNKS; i++) {
                loc[i] = in.get() & 0xFF;
                if (loc[i] > LOC_FRAME) throw new IOException("bad chunk location " + loc[i]);
                if (loc[i] != LOC_NONE) {
                    raw[i] = in.getInt();
                    ts[i] = in.getInt();
                    if (raw[i] <= 0) throw new IOException("bad chunk size");
                    total += raw[i];
                }
                if (loc[i] == LOC_FRAME) {
                    frameLen[i] = in.getInt();
                    if (frameLen[i] <= 0) throw new IOException("bad frame size");
                }
            }
            if (INNER_HEADER_SIZE + total > Integer.MAX_VALUE - 16) throw new IOException("region too large");

            int segCodec = in.get() & 0xFF;
            byte[][] segChunks = null;
            if (segCodec != SEG_NONE) {
                int segRaw = in.getInt();
                int segLen = in.getInt();
                if (segLen <= 0 || segLen > in.remaining() || segRaw <= 0) throw new IOException("bad segment size");
                byte[] seg = new byte[segLen];
                in.get(seg);
                d.segment = new Segment(segCodec, seg, segRaw, (flags & 1) != 0);
                segChunks = decodeSegment(d.segment);
            }

            byte[] body = new byte[(int) (INNER_HEADER_SIZE + total)];
            ByteBuffer out = ByteBuffer.wrap(body);
            for (int i = 0; i < CHUNKS; i++) {
                out.putInt(raw[i]);
                out.putInt(ts[i]);
            }
            int pos = INNER_HEADER_SIZE;
            for (int i = 0; i < CHUNKS; i++) {
                switch (loc[i]) {
                    case LOC_SEGMENT -> {
                        if (segChunks == null || segChunks[i] == null || segChunks[i].length != raw[i]) {
                            throw new IOException("segment chunk " + i + " missing or wrong size");
                        }
                        System.arraycopy(segChunks[i], 0, body, pos, raw[i]);
                        d.inSegment.set(i);
                    }
                    case LOC_FRAME -> {
                        if (frameLen[i] > in.remaining()) throw new IOException("frame truncated");
                        byte[] frame = new byte[frameLen[i]];
                        in.get(frame);
                        long n = IcDictionaries.decompressFrame(d.dict, body, pos, raw[i], frame, 0, frame.length);
                        if (ZstdSupport.isError(n) || n != raw[i]) {
                            throw new IOException("frame " + i + " failed to decompress");
                        }
                        d.frames[i] = frame;
                    }
                    default -> { }
                }
                pos += raw[i];
            }
            if (in.hasRemaining()) throw new IOException("trailing bytes in Intercooler payload");
            d.body = body;
            return d;
        } catch (java.nio.BufferUnderflowException e) {
            throw new IOException("truncated Intercooler payload", e);
        }
    }

    private static final int BITMAP_BYTES = CHUNKS / 8;

    private static byte[][] decodeSegment(Segment seg) throws IOException {
        byte[] b = seg.bytes();
        if (b.length < BITMAP_BYTES) throw new IOException("segment too short");
        boolean[] present = new boolean[CHUNKS];
        int[] raw = new int[CHUNKS];
        int members = 0;
        for (int i = 0; i < CHUNKS; i++) {
            present[i] = (b[i >>> 3] & (1 << (i & 7))) != 0;
            if (present[i]) members++;
        }
        int hdr = BITMAP_BYTES + members * 4;
        if (b.length <= hdr) throw new IOException("segment too short");
        ByteBuffer lens = ByteBuffer.wrap(b, BITMAP_BYTES, members * 4);
        for (int i = 0; i < CHUNKS; i++) if (present[i]) raw[i] = lens.getInt();
        byte[] blob = new byte[seg.rawLen()];
        long n = ZstdSupport.decompress(blob, 0, blob.length, b, hdr, b.length - hdr);
        if (ZstdSupport.isError(n) || n != blob.length) throw new IOException("segment failed to decompress");
        if (seg.codec() == SEG_ZSTD_COLUMN) {
            return NbtColumnCodec.decode(blob, present);
        }
        if (seg.codec() == SEG_ZSTD_RAW) {
            byte[][] out = new byte[CHUNKS][];
            int pos = 0;
            for (int i = 0; i < CHUNKS; i++) {
                if (!present[i]) continue;
                if (pos + raw[i] > blob.length) throw new IOException("raw segment truncated");
                out[i] = Arrays.copyOfRange(blob, pos, pos + raw[i]);
                pos += raw[i];
            }
            if (pos != blob.length) throw new IOException("raw segment size mismatch");
            return out;
        }
        throw new IOException("unknown segment codec " + seg.codec());
    }

    // ---------------------------------------------------------------------
    // Hot encode
    // ---------------------------------------------------------------------

    /** Chunk source for the encoder; avoids copying chunk bytes out of the region body. */
    public interface ChunkBytes {
        byte[] array(int idx);
        int offset(int idx);
    }

    /**
     * Encodes a hot payload. Chunks in {@code inSegment} are served from
     * {@code segment} as is; every other present chunk is stored as a frame.
     * {@code frames[i]} is reused when non-null, otherwise compressed here and
     * written back into the array so the caller can cache it.
     */
    public static byte[] encodeHot(int[] sizes, int[] ts, ChunkBytes data, byte[][] frames,
                                   BitSet inSegment, @Nullable Segment segment,
                                   @Nullable IcDictionaries.Dict dict, int level) throws IOException {
        // Carry the cold segment over only while at least half of what it holds
        // is still live. Otherwise its live chunks become hot frames and the
        // segment is dropped, so rewritten chunks never bloat a file for long
        // (the next idle cold pass packs everything again).
        boolean segmentUsed = false;
        if (segment != null) {
            long liveRaw = 0;
            for (int i = inSegment.nextSetBit(0); i >= 0; i = inSegment.nextSetBit(i + 1)) {
                if (sizes[i] > 0) liveRaw += sizes[i];
            }
            segmentUsed = liveRaw > 0 && liveRaw * 2 >= segmentMemberRaw(segment);
            if (!segmentUsed) inSegment.clear(); // tells the caller the segment was dropped
        }
        byte[] scratch = null;
        for (int i = 0; i < CHUNKS; i++) {
            if (sizes[i] <= 0) continue;
            if (segmentUsed && inSegment.get(i)) continue;
            if (frames[i] != null) continue;
            int bound = (int) ZstdSupport.compressBound(sizes[i]);
            if (scratch == null || scratch.length < bound) scratch = new byte[bound];
            long n = IcDictionaries.compressFrame(dict, level, scratch, 0, bound, data.array(i), data.offset(i), sizes[i]);
            if (ZstdSupport.isError(n)) throw new IOException("zstd frame error: " + ZstdSupport.getErrorName(n));
            frames[i] = Arrays.copyOf(scratch, (int) n);
        }

        ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
        DataOutputStream out = new DataOutputStream(bos);
        out.writeByte(TIER_HOT);
        out.writeByte(segmentUsed && segment.lightStripped() ? 1 : 0);
        writeDict(out, dict);
        for (int i = 0; i < CHUNKS; i++) {
            if (sizes[i] <= 0) { out.writeByte(LOC_NONE); continue; }
            boolean seg = segmentUsed && inSegment.get(i);
            out.writeByte(seg ? LOC_SEGMENT : LOC_FRAME);
            out.writeInt(sizes[i]);
            out.writeInt(ts[i]);
            if (!seg) out.writeInt(frames[i].length);
        }
        if (segmentUsed) {
            out.writeByte(segment.codec());
            out.writeInt(segment.rawLen());
            out.writeInt(segment.bytes().length);
            out.write(segment.bytes());
        } else {
            out.writeByte(SEG_NONE);
        }
        for (int i = 0; i < CHUNKS; i++) {
            if (sizes[i] <= 0 || (segmentUsed && inSegment.get(i))) continue;
            out.write(frames[i]);
        }
        out.flush();
        return bos.toByteArray();
    }

    /** Total raw size of every chunk the segment holds, live or superseded. */
    static long segmentMemberRaw(Segment seg) {
        byte[] b = seg.bytes();
        if (b.length < BITMAP_BYTES) return Long.MAX_VALUE;
        int members = 0;
        for (int i = 0; i < BITMAP_BYTES; i++) members += Integer.bitCount(b[i] & 0xFF);
        if (b.length < BITMAP_BYTES + members * 4) return Long.MAX_VALUE;
        ByteBuffer lens = ByteBuffer.wrap(b, BITMAP_BYTES, members * 4);
        long total = 0;
        for (int i = 0; i < members; i++) total += lens.getInt();
        return total;
    }

    private static void writeDict(DataOutputStream out, @Nullable IcDictionaries.Dict dict) throws IOException {
        if (dict == null) {
            out.writeInt(0);
            out.writeByte(0);
            return;
        }
        out.writeInt(dict.id());
        if (dict.builtin()) {
            out.writeByte(0);
        } else {
            out.writeByte(1);
            out.writeInt(dict.bytes().length);
            out.write(dict.bytes());
        }
    }

    // ---------------------------------------------------------------------
    // Cold encode
    // ---------------------------------------------------------------------

    public record ColdResult(byte[] payload, boolean usedColumns, long encodeNs) {}

    /**
     * Deep-compresses a standard linear body into a cold payload: all chunks in
     * one solid segment (column transform + zstd at {@code level}). The column
     * transform is verified by a full decode; if it does not round trip, the
     * segment falls back to plain concatenated chunk bytes.
     */
    public static ColdResult encodeCold(byte[] body, int level, boolean stripLight) throws IOException {
        long start = System.nanoTime();
        if (body.length < INNER_HEADER_SIZE) throw new IOException("body too short");
        ByteBuffer hdr = ByteBuffer.wrap(body, 0, INNER_HEADER_SIZE);
        int[] sizes = new int[CHUNKS];
        int[] ts = new int[CHUNKS];
        byte[][] arrays = new byte[CHUNKS][];
        int[] offsets = new int[CHUNKS];
        int pos = INNER_HEADER_SIZE;
        boolean[] present = new boolean[CHUNKS];
        for (int i = 0; i < CHUNKS; i++) {
            sizes[i] = hdr.getInt();
            ts[i] = hdr.getInt();
            if (sizes[i] < 0 || pos + (long) sizes[i] > body.length) throw new IOException("bad body");
            if (sizes[i] > 0) {
                arrays[i] = body;
                offsets[i] = pos;
                present[i] = true;
            }
            pos += sizes[i];
        }
        if (pos != body.length) throw new IOException("body size mismatch");

        boolean stripped = false;
        if (stripLight) {
            for (int i = 0; i < CHUNKS; i++) {
                if (!present[i]) continue;
                byte[] s = NbtLightStripper.strip(arrays[i], offsets[i], sizes[i]);
                if (s != null) {
                    arrays[i] = s;
                    offsets[i] = 0;
                    sizes[i] = s.length;
                    stripped = true;
                }
            }
        }

        byte[] blob = null;
        int codec = SEG_ZSTD_COLUMN;
        try {
            blob = NbtColumnCodec.encode(arrays, offsets, sizes);
            byte[][] back = NbtColumnCodec.decode(blob, present);
            for (int i = 0; i < CHUNKS; i++) {
                if (!present[i]) continue;
                if (back[i] == null || !Arrays.equals(back[i], 0, back[i].length,
                        arrays[i], offsets[i], offsets[i] + sizes[i])) {
                    throw new IOException("column round trip mismatch at chunk " + i);
                }
            }
        } catch (IOException | RuntimeException e) {
            IntercoolerRuntime.LOGGER.debug("[Intercooler] Column transform skipped: {}", e.toString());
            blob = null;
        }
        if (blob == null) {
            codec = SEG_ZSTD_RAW;
            ByteArrayOutputStream raw = new ByteArrayOutputStream(body.length);
            for (int i = 0; i < CHUNKS; i++) {
                if (present[i]) raw.write(arrays[i], offsets[i], sizes[i]);
            }
            blob = raw.toByteArray();
        }

        int bound = (int) ZstdSupport.compressBound(blob.length);
        byte[] comp = new byte[bound];
        long n = ZstdSupport.compressStream(comp, 0, bound, blob, 0, blob.length, level);
        if (ZstdSupport.isError(n)) throw new IOException("zstd error: " + ZstdSupport.getErrorName(n));

        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) n + 16 * 1024);
        DataOutputStream out = new DataOutputStream(bos);
        out.writeByte(TIER_COLD);
        out.writeByte(stripped ? 1 : 0);
        writeDict(out, null);
        for (int i = 0; i < CHUNKS; i++) {
            if (!present[i]) { out.writeByte(LOC_NONE); continue; }
            out.writeByte(LOC_SEGMENT);
            out.writeInt(sizes[i]);
            out.writeInt(ts[i]);
        }
        byte[] bitmap = new byte[BITMAP_BYTES];
        int members = 0;
        for (int i = 0; i < CHUNKS; i++) if (present[i]) { bitmap[i >>> 3] |= (byte) (1 << (i & 7)); members++; }
        out.writeByte(codec);
        out.writeInt(blob.length);
        out.writeInt(BITMAP_BYTES + members * 4 + (int) n);
        out.write(bitmap);
        for (int i = 0; i < CHUNKS; i++) if (present[i]) out.writeInt(sizes[i]);
        out.write(comp, 0, (int) n);
        out.flush();
        return new ColdResult(bos.toByteArray(), codec == SEG_ZSTD_COLUMN, System.nanoTime() - start);
    }
}
