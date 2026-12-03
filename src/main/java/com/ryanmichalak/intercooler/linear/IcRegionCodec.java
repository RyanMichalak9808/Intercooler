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
 * u8   segmentCodec    0 none, 1 zstd(column blob), 2 zstd(raw concatenation), 3 multi-part
 *   if != 0: i32 rawLen, i32 segmentLen, segment bytes =
 *            128-byte member bitmap, i32 raw size per member, then
 *              codec 1/2: one zstd frame
 *              codec 3:   u8 partCount, then per part: u8 codec (1/2), i32 rawLen,
 *                         i32 partLen, part bytes (bitmap + sizes + frame, as codec 1/2)
 *            (members can be a superset of the chunks still served from it)
 *            Multi-part segments (1.0.3+) keep each part's working set bounded, so
 *            very tall regions (Terrain Diffusion scale 6, ~156 sections per chunk)
 *            never need gigabytes of heap to pack or unpack. A region that fits in
 *            one part is still written as codec 1/2, readable by 1.0.0-1.0.2.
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
    static final int SEG_NONE = 0, SEG_ZSTD_COLUMN = 1, SEG_ZSTD_RAW = 2, SEG_MULTI = 3;
    static final int MAX_PARTS = 64;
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
            if (segCodec != SEG_NONE) {
                int segRaw = in.getInt();
                int segLen = in.getInt();
                if (segLen <= 0 || segLen > in.remaining() || segRaw <= 0) throw new IOException("bad segment size");
                byte[] seg = new byte[segLen];
                in.get(seg);
                d.segment = new Segment(segCodec, seg, segRaw, (flags & 1) != 0);
            }

            byte[] body = new byte[(int) (INNER_HEADER_SIZE + total)];
            ByteBuffer out = ByteBuffer.wrap(body);
            int[] at = new int[CHUNKS];
            int pos = INNER_HEADER_SIZE;
            for (int i = 0; i < CHUNKS; i++) {
                out.putInt(raw[i]);
                out.putInt(ts[i]);
                at[i] = pos;
                pos += raw[i];
            }
            if (d.segment != null) {
                // Unpack straight into the body, one chunk at a time; members that were
                // superseded by newer hot frames are simply skipped.
                decodeSegment(d.segment, (i, a, off, n) -> {
                    if (loc[i] != LOC_SEGMENT) return;
                    if (n != raw[i]) throw new IOException("segment chunk " + i + " has wrong size");
                    System.arraycopy(a, off, body, at[i], n);
                    d.inSegment.set(i);
                });
            }
            for (int i = 0; i < CHUNKS; i++) {
                switch (loc[i]) {
                    case LOC_SEGMENT -> {
                        if (!d.inSegment.get(i)) throw new IOException("segment chunk " + i + " missing");
                    }
                    case LOC_FRAME -> {
                        if (frameLen[i] > in.remaining()) throw new IOException("frame truncated");
                        byte[] frame = new byte[frameLen[i]];
                        in.get(frame);
                        long n = IcDictionaries.decompressFrame(d.dict, body, at[i], raw[i], frame, 0, frame.length);
                        if (ZstdSupport.isError(n) || n != raw[i]) {
                            throw new IOException("frame " + i + " failed to decompress");
                        }
                        d.frames[i] = frame;
                    }
                    default -> { }
                }
            }
            if (in.hasRemaining()) throw new IOException("trailing bytes in Intercooler payload");
            d.body = body;
            return d;
        } catch (java.nio.BufferUnderflowException e) {
            throw new IOException("truncated Intercooler payload", e);
        }
    }

    private static final int BITMAP_BYTES = CHUNKS / 8;

    /** Receives one unpacked segment member; {@code a} may be reused after the call returns. */
    @FunctionalInterface
    interface MemberSink {
        void accept(int index, byte[] a, int off, int n) throws IOException;
    }

    /** Unpacks every member of {@code seg} into {@code sink}, one part at a time. */
    static void decodeSegment(Segment seg, MemberSink sink) throws IOException {
        decodeSegment(seg.codec(), seg.bytes(), 0, seg.bytes().length, seg.rawLen(), sink, 0);
    }

    /** Old API kept for tests and tools: every member as its own array. */
    static byte[][] decodeSegment(Segment seg) throws IOException {
        byte[][] out = new byte[CHUNKS][];
        decodeSegment(seg, (i, a, off, n) -> out[i] = Arrays.copyOfRange(a, off, off + n));
        return out;
    }

    private static void decodeSegment(int codec, byte[] b, int off, int len, int rawLen, MemberSink sink, int depth)
            throws IOException {
        if (len < BITMAP_BYTES) throw new IOException("segment too short");
        boolean[] present = new boolean[CHUNKS];
        int[] raw = new int[CHUNKS];
        int members = 0;
        for (int i = 0; i < CHUNKS; i++) {
            present[i] = (b[off + (i >>> 3)] & (1 << (i & 7))) != 0;
            if (present[i]) members++;
        }
        int hdr = BITMAP_BYTES + members * 4;
        if (len <= hdr) throw new IOException("segment too short");
        ByteBuffer lens = ByteBuffer.wrap(b, off + BITMAP_BYTES, members * 4);
        for (int i = 0; i < CHUNKS; i++) if (present[i]) raw[i] = lens.getInt();

        if (codec == SEG_MULTI) {
            if (depth > 0) throw new IOException("nested multi-part segment");
            ByteBuffer in = ByteBuffer.wrap(b, off + hdr, len - hdr);
            try {
                int parts = in.get() & 0xFF;
                if (parts < 1 || parts > MAX_PARTS) throw new IOException("bad segment part count " + parts);
                boolean[] seen = new boolean[CHUNKS];
                for (int p = 0; p < parts; p++) {
                    int partCodec = in.get() & 0xFF;
                    int partRaw = in.getInt();
                    int partLen = in.getInt();
                    if (partCodec != SEG_ZSTD_COLUMN && partCodec != SEG_ZSTD_RAW) {
                        throw new IOException("bad segment part codec " + partCodec);
                    }
                    if (partLen <= 0 || partLen > in.remaining() || partRaw <= 0) throw new IOException("bad segment part size");
                    int partOff = in.position();
                    decodeSegment(partCodec, b, partOff, partLen, partRaw, (i, a, o, n) -> {
                        if (!present[i] || seen[i] || n != raw[i]) throw new IOException("segment part member " + i + " mismatch");
                        seen[i] = true;
                        sink.accept(i, a, o, n);
                    }, depth + 1);
                    in.position(partOff + partLen);
                }
                if (in.hasRemaining()) throw new IOException("trailing bytes in multi-part segment");
                for (int i = 0; i < CHUNKS; i++) {
                    if (present[i] && !seen[i]) throw new IOException("segment member " + i + " missing from parts");
                }
            } catch (java.nio.BufferUnderflowException e) {
                throw new IOException("truncated multi-part segment", e);
            }
            return;
        }

        byte[] blob = new byte[rawLen];
        long n = ZstdSupport.decompress(blob, 0, blob.length, b, off + hdr, len - hdr);
        if (ZstdSupport.isError(n) || n != blob.length) throw new IOException("segment failed to decompress");
        if (codec == SEG_ZSTD_COLUMN) {
            NbtColumnCodec.decode(blob, 0, blob.length, present, (i, a, cn) -> {
                if (cn != raw[i]) throw new IOException("segment member " + i + " has wrong size");
                sink.accept(i, a, 0, cn);
            });
            return;
        }
        if (codec == SEG_ZSTD_RAW) {
            int pos = 0;
            for (int i = 0; i < CHUNKS; i++) {
                if (!present[i]) continue;
                if (pos + raw[i] > blob.length) throw new IOException("raw segment truncated");
                sink.accept(i, blob, pos, raw[i]);
                pos += raw[i];
            }
            if (pos != blob.length) throw new IOException("raw segment size mismatch");
            return;
        }
        throw new IOException("unknown segment codec " + codec);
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

    public record ColdResult(byte[] payload, boolean usedColumns, long encodeNs, int parts) {
        public ColdResult(byte[] payload, boolean usedColumns, long encodeNs) { this(payload, usedColumns, encodeNs, 1); }
    }

    /** How cold packing may use memory. */
    public record ColdOptions(int level, int windowLog, long partRawBudget, boolean stripLight) {
        /** Old behaviour: zstd's own window, everything in one part. */
        public static ColdOptions unbounded(int level, boolean stripLight) {
            return new ColdOptions(level, 0, Long.MAX_VALUE, stripLight);
        }
    }

    /** Slice fed to zstd per native call, so a level 19-22 job never blocks garbage collection for long. */
    static final int COLD_SLICE_BYTES = 256 * 1024;

    public static ColdResult encodeCold(byte[] body, int level, boolean stripLight) throws IOException {
        return encodeCold(body, ColdOptions.unbounded(level, stripLight));
    }

    /**
     * Deep-compresses a standard linear body into a cold payload. Chunks are packed in
     * chunk order into parts of at most {@code opts.partRawBudget()} raw bytes (always at
     * least one chunk per part). Each part is column transformed, verified by a streaming
     * decode (no second copy of the part is kept) and zstd compressed on a short-lived
     * context with a capped window. A part whose column transform does not round trip falls
     * back to plain concatenated chunk bytes.
     */
    public static ColdResult encodeCold(byte[] body, ColdOptions opts) throws IOException {
        return encodeCold(body, opts, null, null, 0);
    }

    /**
     * Like {@link #encodeCold(byte[], ColdOptions)}, but only the chunks set in
     * {@code coldOnly} go into the cold segment (null = every present chunk). The
     * other present chunks stay hot: each is written as its own frame with
     * {@code frameDict} at {@code frameLevel}, exactly like a hot flush would. A
     * payload with frames is tagged {@link #TIER_HOT}, so a later full cold pass
     * still packs it; one without frames is {@link #TIER_COLD}.
     */
    public static ColdResult encodeCold(byte[] body, ColdOptions opts, @Nullable BitSet coldOnly,
                                        @Nullable IcDictionaries.Dict frameDict, int frameLevel) throws IOException {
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

        // members = chunks packed into the segment; hot = present chunks kept as frames.
        boolean[] members = new boolean[CHUNKS];
        boolean[] hot = new boolean[CHUNKS];
        int memberCount = 0;
        for (int i = 0; i < CHUNKS; i++) {
            if (!present[i]) continue;
            if (coldOnly == null || coldOnly.get(i)) { members[i] = true; memberCount++; }
            else hot[i] = true;
        }
        if (memberCount == 0) throw new IOException("no chunks selected for the cold segment");

        // Hot frames are compressed from the original (never light-stripped) bytes.
        byte[][] frames = new byte[CHUNKS][];
        boolean anyFrames = false;
        byte[] scratch = null;
        for (int i = 0; i < CHUNKS; i++) {
            if (!hot[i]) continue;
            int bound = (int) ZstdSupport.compressBound(sizes[i]);
            if (scratch == null || scratch.length < bound) scratch = new byte[bound];
            long n = IcDictionaries.compressFrame(frameDict, frameLevel, scratch, 0, bound, arrays[i], offsets[i], sizes[i]);
            if (ZstdSupport.isError(n)) throw new IOException("zstd frame error: " + ZstdSupport.getErrorName(n));
            frames[i] = Arrays.copyOf(scratch, (int) n);
            anyFrames = true;
        }
        scratch = null;

        boolean stripped = false;
        if (opts.stripLight()) {
            for (int i = 0; i < CHUNKS; i++) {
                if (!members[i]) continue;
                byte[] s = NbtLightStripper.strip(arrays[i], offsets[i], sizes[i]);
                if (s != null) {
                    arrays[i] = s;
                    offsets[i] = 0;
                    sizes[i] = s.length;
                    stripped = true;
                }
            }
        }

        // Group members into parts by raw size.
        long budget = Math.max(1L, opts.partRawBudget());
        java.util.List<boolean[]> groups = new java.util.ArrayList<>();
        boolean[] cur = null;
        long curRaw = 0;
        for (int i = 0; i < CHUNKS; i++) {
            if (!members[i]) continue;
            if (cur == null || (curRaw > 0 && curRaw + sizes[i] > budget && groups.size() < MAX_PARTS)) {
                cur = new boolean[CHUNKS];
                groups.add(cur);
                curRaw = 0;
            }
            cur[i] = true;
            curRaw += sizes[i];
        }

        boolean allColumns = true;
        byte[][] partBytes = new byte[groups.size()][];
        int[] partCodec = new int[groups.size()];
        int[] partRaw = new int[groups.size()];
        for (int p = 0; p < groups.size(); p++) {
            Part part = encodePart(groups.get(p), arrays, offsets, sizes, opts);
            partBytes[p] = part.bytes;
            partCodec[p] = part.codec;
            partRaw[p] = part.rawLen;
            allColumns &= part.codec == SEG_ZSTD_COLUMN;
        }

        int segCodec;
        byte[] segBytes;
        long segRawTotal;
        if (groups.size() == 1) {
            segCodec = partCodec[0];
            segBytes = partBytes[0];
            segRawTotal = partRaw[0];
        } else {
            segCodec = SEG_MULTI;
            byte[] bitmap = new byte[BITMAP_BYTES];
            for (int i = 0; i < CHUNKS; i++) if (members[i]) bitmap[i >>> 3] |= (byte) (1 << (i & 7));
            long len = BITMAP_BYTES + memberCount * 4L + 1;
            segRawTotal = 0;
            for (int p = 0; p < groups.size(); p++) {
                len += 9L + partBytes[p].length;
                segRawTotal += partRaw[p];
            }
            if (len > Integer.MAX_VALUE - 1024) throw new IOException("cold segment too large");
            ByteBuffer sb = ByteBuffer.allocate((int) len);
            sb.put(bitmap);
            for (int i = 0; i < CHUNKS; i++) if (members[i]) sb.putInt(sizes[i]);
            sb.put((byte) groups.size());
            for (int p = 0; p < groups.size(); p++) {
                sb.put((byte) partCodec[p]);
                sb.putInt(partRaw[p]);
                sb.putInt(partBytes[p].length);
                sb.put(partBytes[p]);
                partBytes[p] = null;
            }
            segBytes = sb.array();
        }
        // rawLen is informational for multi-part segments; clamp so it always fits the i32 field.
        int segRawField = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, segRawTotal));

        long frameTotal = 0;
        for (byte[] f : frames) if (f != null) frameTotal += f.length;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(
                (int) Math.min(Integer.MAX_VALUE - 1024, segBytes.length + frameTotal + CHUNKS * 13L + 64));
        DataOutputStream out = new DataOutputStream(bos);
        out.writeByte(anyFrames ? TIER_HOT : TIER_COLD);
        out.writeByte(stripped ? 1 : 0);
        writeDict(out, anyFrames ? frameDict : null);
        for (int i = 0; i < CHUNKS; i++) {
            if (!present[i]) { out.writeByte(LOC_NONE); continue; }
            out.writeByte(members[i] ? LOC_SEGMENT : LOC_FRAME);
            out.writeInt(sizes[i]);
            out.writeInt(ts[i]);
            if (!members[i]) out.writeInt(frames[i].length);
        }
        out.writeByte(segCodec);
        out.writeInt(segRawField);
        out.writeInt(segBytes.length);
        out.write(segBytes);
        for (int i = 0; i < CHUNKS; i++) {
            if (frames[i] != null) out.write(frames[i]);
        }
        out.flush();
        return new ColdResult(bos.toByteArray(), allColumns, System.nanoTime() - start, groups.size());
    }

    private record Part(int codec, byte[] bytes, int rawLen) {}

    /** Packs the members flagged in {@code members}: bitmap + sizes + one zstd frame. */
    private static Part encodePart(boolean[] members, byte[][] arrays, int[] offsets, int[] sizes, ColdOptions opts)
            throws IOException {
        byte[][] sub = new byte[CHUNKS][];
        int count = 0;
        long rawTotal = 0;
        for (int i = 0; i < CHUNKS; i++) {
            if (!members[i]) continue;
            sub[i] = arrays[i];
            count++;
            rawTotal += sizes[i];
        }

        byte[] blob = null;
        int codec = SEG_ZSTD_COLUMN;
        try {
            blob = NbtColumnCodec.encode(sub, offsets, sizes);
            NbtColumnCodec.decode(blob, 0, blob.length, members, (i, a, n) -> {
                if (n != sizes[i] || !Arrays.equals(a, 0, n, arrays[i], offsets[i], offsets[i] + sizes[i])) {
                    throw new IOException("column round trip mismatch at chunk " + i);
                }
            });
        } catch (IOException | RuntimeException e) {
            IntercoolerRuntime.LOGGER.debug("[Intercooler] Column transform skipped: {}", e.toString());
            blob = null;
        }
        if (blob == null) {
            if (rawTotal > Integer.MAX_VALUE - 16) throw new IOException("cold part too large");
            codec = SEG_ZSTD_RAW;
            blob = new byte[(int) rawTotal];
            int p = 0;
            for (int i = 0; i < CHUNKS; i++) {
                if (!members[i]) continue;
                System.arraycopy(arrays[i], offsets[i], blob, p, sizes[i]);
                p += sizes[i];
            }
        }

        // Cold data shrinks at least 3-4x, so start with a quarter-size output buffer and
        // only fall back to the full worst-case bound if the frame did not fit.
        int hdr = BITMAP_BYTES + count * 4;
        int bound = (int) ZstdSupport.compressBound(blob.length);
        int guess = Math.min(bound, blob.length / 4 + 1024 * 1024);
        byte[] comp = new byte[hdr + guess];
        long n;
        try {
            n = ZstdSupport.compressStreamBounded(comp, hdr, guess, blob, 0, blob.length,
                    opts.level(), opts.windowLog(), COLD_SLICE_BYTES);
        } catch (ZstdSupport.DestinationTooSmallException e) {
            n = -1;
        }
        if (n < 0 || ZstdSupport.isError(n)) {
            comp = null;
            comp = new byte[hdr + bound];
            n = ZstdSupport.compressStreamBounded(comp, hdr, bound, blob, 0, blob.length,
                    opts.level(), opts.windowLog(), COLD_SLICE_BYTES);
        }
        if (ZstdSupport.isError(n)) throw new IOException("zstd error: " + ZstdSupport.getErrorName(n));
        int rawLen = blob.length;
        blob = null;

        ByteBuffer hb = ByteBuffer.wrap(comp, 0, hdr);
        byte[] bitmap = new byte[BITMAP_BYTES];
        for (int i = 0; i < CHUNKS; i++) if (members[i]) bitmap[i >>> 3] |= (byte) (1 << (i & 7));
        hb.put(bitmap);
        for (int i = 0; i < CHUNKS; i++) if (members[i]) hb.putInt(sizes[i]);
        byte[] bytes = comp.length == hdr + n ? comp : Arrays.copyOf(comp, hdr + (int) n);
        return new Part(codec, bytes, rawLen);
    }
}
