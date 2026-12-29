package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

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

    /**
     * One independently packed piece of a cold segment: member bitmap, member sizes and one
     * zstd frame, exactly as stored. A region keeps these bytes and unpacks a piece only when
     * one of its chunks is asked for. Also serves as the lock for unpacking that piece.
     */
    static final class SegPart {
        final int codec;
        final byte[] b;
        final int off;
        final int len;
        final int rawLen;
        final BitSet members = new BitSet(CHUNKS);
        final int[] sizes = new int[CHUNKS];
        final long memberRaw;

        SegPart(int codec, byte[] b, int off, int len, int rawLen) throws IOException {
            if (codec != SEG_ZSTD_COLUMN && codec != SEG_ZSTD_RAW) throw new IOException("bad segment part codec " + codec);
            if (len < BITMAP_BYTES || rawLen <= 0) throw new IOException("segment part too short");
            this.codec = codec; this.b = b; this.off = off; this.len = len; this.rawLen = rawLen;
            for (int i = 0; i < CHUNKS; i++) if ((b[off + (i >>> 3)] & (1 << (i & 7))) != 0) members.set(i);
            int hdr = BITMAP_BYTES + members.cardinality() * 4;
            if (len <= hdr) throw new IOException("segment part too short");
            ByteBuffer lens = ByteBuffer.wrap(b, off + BITMAP_BYTES, hdr - BITMAP_BYTES);
            long total = 0;
            for (int i = members.nextSetBit(0); i >= 0; i = members.nextSetBit(i + 1)) {
                sizes[i] = lens.getInt();
                if (sizes[i] <= 0) throw new IOException("bad segment member size");
                total += sizes[i];
            }
            memberRaw = total;
        }

        /** The same piece in an array of its own, so the rest of the old segment can be freed. */
        SegPart detached() throws IOException {
            return off == 0 && len == b.length ? this
                    : new SegPart(codec, Arrays.copyOfRange(b, off, off + len), 0, len, rawLen);
        }

        void unpack(MemberSink sink) throws IOException {
            decodeSegment(codec, b, off, len, rawLen, sink, 0);
        }
    }

    /** Splits a segment into its pieces without unpacking any of them. */
    static List<SegPart> partsOf(@Nullable Segment seg) throws IOException {
        if (seg == null) return List.of();
        byte[] b = seg.bytes();
        if (seg.codec() != SEG_MULTI) return List.of(new SegPart(seg.codec(), b, 0, b.length, seg.rawLen()));
        if (b.length < BITMAP_BYTES) throw new IOException("segment too short");
        int members = 0;
        for (int i = 0; i < BITMAP_BYTES; i++) members += Integer.bitCount(b[i] & 0xFF);
        int hdr = BITMAP_BYTES + members * 4;
        if (b.length <= hdr) throw new IOException("segment too short");
        ByteBuffer in = ByteBuffer.wrap(b, hdr, b.length - hdr);
        try {
            int count = in.get() & 0xFF;
            if (count < 1 || count > MAX_PARTS) throw new IOException("bad segment part count " + count);
            List<SegPart> parts = new ArrayList<>(count);
            for (int p = 0; p < count; p++) {
                int codec = in.get() & 0xFF;
                int raw = in.getInt();
                int len = in.getInt();
                if (len <= 0 || len > in.remaining()) throw new IOException("bad segment part size");
                parts.add(new SegPart(codec, b, in.position(), len, raw));
                in.position(in.position() + len);
            }
            if (in.hasRemaining()) throw new IOException("trailing bytes in multi-part segment");
            return parts;
        } catch (java.nio.BufferUnderflowException e) {
            throw new IOException("truncated multi-part segment", e);
        }
    }

    /** Joins pieces back into a segment; one piece alone keeps the plain layout. */
    static Segment joinParts(List<SegPart> parts, boolean lightStripped) throws IOException {
        if (parts.size() == 1) {
            SegPart p = parts.get(0).detached();
            return new Segment(p.codec, p.b, p.rawLen, lightStripped);
        }
        BitSet all = new BitSet(CHUNKS);
        int[] sizes = new int[CHUNKS];
        long len = 1, raw = 0;
        for (SegPart p : parts) {
            all.or(p.members);
            for (int i = p.members.nextSetBit(0); i >= 0; i = p.members.nextSetBit(i + 1)) sizes[i] = p.sizes[i];
            len += 9L + p.len;
            raw += p.rawLen;
        }
        len += BITMAP_BYTES + all.cardinality() * 4L;
        if (len > Integer.MAX_VALUE - 1024) throw new IOException("cold segment too large");
        ByteBuffer sb = ByteBuffer.allocate((int) len);
        byte[] bitmap = new byte[BITMAP_BYTES];
        for (int i = all.nextSetBit(0); i >= 0; i = all.nextSetBit(i + 1)) bitmap[i >>> 3] |= (byte) (1 << (i & 7));
        sb.put(bitmap);
        for (int i = all.nextSetBit(0); i >= 0; i = all.nextSetBit(i + 1)) sb.putInt(sizes[i]);
        sb.put((byte) parts.size());
        for (SegPart p : parts) {
            sb.put((byte) p.codec);
            sb.putInt(p.rawLen);
            sb.putInt(p.len);
            sb.put(p.b, p.off, p.len);
        }
        // rawLen is informational for multi-part segments; clamp so it always fits the i32 field.
        return new Segment(SEG_MULTI, sb.array(), (int) Math.min(Integer.MAX_VALUE, Math.max(1L, raw)), lightStripped);
    }

    /** A payload split into its pieces, with nothing unpacked yet. */
    static final class Parsed {
        int tier;
        final int[] sizes = new int[CHUNKS];
        final int[] timestamps = new int[CHUNKS];
        final byte[][] frames = new byte[CHUNKS][];
        /** Chunks served from the segment. */
        final BitSet inSegment = new BitSet(CHUNKS);
        @Nullable Segment segment;
        List<SegPart> parts = List.of();
        @Nullable IcDictionaries.Dict dict;
        long totalRaw;
    }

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

    /** Reads the chunk table, the frames and the segment pieces; nothing is decompressed. */
    static Parsed parse(byte[] payload, int length) throws IOException {
        ByteBuffer in = ByteBuffer.wrap(payload, 0, length);
        try {
            Parsed d = new Parsed();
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

            int[] frameLen = new int[CHUNKS];
            for (int i = 0; i < CHUNKS; i++) {
                int loc = in.get() & 0xFF;
                if (loc > LOC_FRAME) throw new IOException("bad chunk location " + loc);
                if (loc == LOC_NONE) continue;
                d.sizes[i] = in.getInt();
                d.timestamps[i] = in.getInt();
                if (d.sizes[i] <= 0) throw new IOException("bad chunk size");
                d.totalRaw += d.sizes[i];
                if (loc == LOC_FRAME) {
                    frameLen[i] = in.getInt();
                    if (frameLen[i] <= 0) throw new IOException("bad frame size");
                } else {
                    d.inSegment.set(i);
                }
            }
            if (INNER_HEADER_SIZE + d.totalRaw > Integer.MAX_VALUE - 16) throw new IOException("region too large");

            int segCodec = in.get() & 0xFF;
            if (segCodec != SEG_NONE) {
                int segRaw = in.getInt();
                int segLen = in.getInt();
                if (segLen <= 0 || segLen > in.remaining() || segRaw <= 0) throw new IOException("bad segment size");
                byte[] seg = new byte[segLen];
                in.get(seg);
                d.segment = new Segment(segCodec, seg, segRaw, (flags & 1) != 0);
                d.parts = partsOf(d.segment);
            }
            for (int i = d.inSegment.nextSetBit(0); i >= 0; i = d.inSegment.nextSetBit(i + 1)) {
                boolean found = false;
                for (SegPart p : d.parts) {
                    if (!p.members.get(i)) continue;
                    if (found || p.sizes[i] != d.sizes[i]) throw new IOException("segment chunk " + i + " mismatch");
                    found = true;
                }
                if (!found) throw new IOException("segment chunk " + i + " missing");
            }
            for (int i = 0; i < CHUNKS; i++) {
                if (frameLen[i] == 0) continue;
                if (frameLen[i] > in.remaining()) throw new IOException("frame truncated");
                d.frames[i] = new byte[frameLen[i]];
                in.get(d.frames[i]);
            }
            if (in.hasRemaining()) throw new IOException("trailing bytes in Intercooler payload");
            return d;
        } catch (java.nio.BufferUnderflowException e) {
            throw new IOException("truncated Intercooler payload", e);
        }
    }

    /** Unpacks one hot frame into {@code dst}. */
    static void unpackFrame(@Nullable IcDictionaries.Dict dict, byte[] frame, byte[] dst, int off, int rawLen, int idx)
            throws IOException {
        long n = IcDictionaries.decompressFrame(dict, dst, off, rawLen, frame, 0, frame.length);
        if (ZstdSupport.isError(n) || n != rawLen) throw new IOException("frame " + idx + " failed to decompress");
    }

    static byte[] packFrame(@Nullable IcDictionaries.Dict dict, int level, byte[] src, int off, int len) throws IOException {
        byte[] scratch = new byte[(int) ZstdSupport.compressBound(len)];
        long n = IcDictionaries.compressFrame(dict, level, scratch, 0, scratch.length, src, off, len);
        if (ZstdSupport.isError(n)) throw new IOException("zstd frame error: " + ZstdSupport.getErrorName(n));
        return Arrays.copyOf(scratch, (int) n);
    }

    /** Unpacks a whole payload. Playing never needs this; the cold pass, verify and backups do. */
    public static Decoded decode(byte[] payload, int length) throws IOException {
        Parsed p = parse(payload, length);
        Decoded d = new Decoded();
        d.tier = p.tier;
        d.dict = p.dict;
        d.segment = p.segment;
        d.frames = p.frames;
        byte[] body = new byte[(int) (INNER_HEADER_SIZE + p.totalRaw)];
        ByteBuffer out = ByteBuffer.wrap(body);
        int[] at = new int[CHUNKS];
        int pos = INNER_HEADER_SIZE;
        for (int i = 0; i < CHUNKS; i++) {
            out.putInt(p.sizes[i]);
            out.putInt(p.timestamps[i]);
            at[i] = pos;
            pos += p.sizes[i];
        }
        if (p.segment != null) {
            // Unpack straight into the body, one chunk at a time; members that were
            // superseded by newer hot frames are simply skipped.
            decodeSegment(p.segment, (i, a, off, n) -> {
                if (!p.inSegment.get(i)) return;
                if (n != p.sizes[i]) throw new IOException("segment chunk " + i + " has wrong size");
                System.arraycopy(a, off, body, at[i], n);
                d.inSegment.set(i);
            });
        }
        if (!d.inSegment.equals(p.inSegment)) throw new IOException("segment chunks missing");
        for (int i = 0; i < CHUNKS; i++) {
            if (p.frames[i] != null) unpackFrame(p.dict, p.frames[i], body, at[i], p.sizes[i], i);
        }
        d.body = body;
        return d;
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

    /** A hot payload plus the segment pieces it still carries. */
    record HotResult(byte[] payload, List<SegPart> parts) {}

    /**
     * Encodes a hot payload. Chunks in {@code inSegment} are served from the segment piece in
     * {@code parts} that holds them; every other present chunk is stored as a frame.
     * {@code frames[i]} is reused when non-null, otherwise compressed here and written back
     * into the array so the caller can cache it.
     *
     * <p>A piece is carried over byte for byte while at least half of what it holds is still
     * live. Otherwise its live chunks become hot frames, are removed from {@code inSegment}
     * and the piece is dropped, so rewritten chunks never bloat a file for long (the next idle
     * cold pass packs everything again).
     */
    static HotResult encodeHot(int[] sizes, int[] ts, ChunkBytes data, byte[][] frames, BitSet inSegment,
                               List<SegPart> parts, boolean lightStripped,
                               @Nullable IcDictionaries.Dict dict, int level) throws IOException {
        List<SegPart> kept = new ArrayList<>(parts.size());
        for (SegPart part : parts) {
            BitSet live = (BitSet) part.members.clone();
            live.and(inSegment);
            long liveRaw = 0;
            boolean allReady = true;
            for (int i = live.nextSetBit(0); i >= 0; i = live.nextSetBit(i + 1)) {
                if (sizes[i] <= 0) { live.clear(i); continue; }
                liveRaw += sizes[i];
                allReady &= frames[i] != null || data.array(i) != null;
            }
            if (liveRaw > 0 && liveRaw * 2 >= part.memberRaw) {
                kept.add(part);
                continue;
            }
            if (!allReady) {
                part.unpack((i, a, off, n) -> {
                    if (live.get(i) && frames[i] == null) frames[i] = packFrame(dict, level, a, off, n);
                });
            }
            inSegment.andNot(live);
        }
        if (kept.size() < parts.size()) {
            for (int i = 0; i < kept.size(); i++) kept.set(i, kept.get(i).detached());
        }
        Segment segment = kept.isEmpty() ? null : joinParts(kept, lightStripped);

        byte[] scratch = null;
        long total = segment == null ? 0 : segment.bytes().length;
        for (int i = 0; i < CHUNKS; i++) {
            if (sizes[i] <= 0 || inSegment.get(i)) continue;
            if (frames[i] == null) {
                if (data.array(i) == null) throw new IOException("chunk " + i + " has no data");
                int bound = (int) ZstdSupport.compressBound(sizes[i]);
                if (scratch == null || scratch.length < bound) scratch = new byte[bound];
                long n = IcDictionaries.compressFrame(dict, level, scratch, 0, bound, data.array(i), data.offset(i), sizes[i]);
                if (ZstdSupport.isError(n)) throw new IOException("zstd frame error: " + ZstdSupport.getErrorName(n));
                frames[i] = Arrays.copyOf(scratch, (int) n);
            }
            total += frames[i].length;
        }

        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(Integer.MAX_VALUE - 1024,
                total + CHUNKS * 13L + 64 + (dict == null || dict.builtin() ? 0 : dict.bytes().length)));
        DataOutputStream out = new DataOutputStream(bos);
        out.writeByte(TIER_HOT);
        out.writeByte(segment != null && lightStripped ? 1 : 0);
        writeDict(out, dict);
        for (int i = 0; i < CHUNKS; i++) {
            if (sizes[i] <= 0) { out.writeByte(LOC_NONE); continue; }
            boolean seg = inSegment.get(i);
            out.writeByte(seg ? LOC_SEGMENT : LOC_FRAME);
            out.writeInt(sizes[i]);
            out.writeInt(ts[i]);
            if (!seg) out.writeInt(frames[i].length);
        }
        if (segment != null) {
            out.writeByte(segment.codec());
            out.writeInt(segment.rawLen());
            out.writeInt(segment.bytes().length);
            out.write(segment.bytes());
        } else {
            out.writeByte(SEG_NONE);
        }
        for (int i = 0; i < CHUNKS; i++) {
            if (sizes[i] <= 0 || inSegment.get(i)) continue;
            out.write(frames[i]);
        }
        out.flush();
        return new HotResult(bos.toByteArray(), kept);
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
        // A file holds at most MAX_PARTS pieces, so very tall regions get bigger ones.
        long memberRaw = 0;
        for (int i = 0; i < CHUNKS; i++) if (members[i]) memberRaw += sizes[i];
        long budget = Math.max(Math.max(1L, opts.partRawBudget()), memberRaw / (MAX_PARTS / 2));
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

        List<SegPart> packed = new ArrayList<>(groups.size());
        for (int p = 0; p < groups.size(); p++) {
            packed.add(new SegPart(partCodec[p], partBytes[p], 0, partBytes[p].length, partRaw[p]));
            partBytes[p] = null;
        }
        Segment joined = joinParts(packed, stripped);
        int segCodec = joined.codec();
        byte[] segBytes = joined.bytes();
        int segRawField = joined.rawLen();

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
