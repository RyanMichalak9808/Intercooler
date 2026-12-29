package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Counts how much of a world sits in the hot tier (per-chunk zstd frames at
 * the live level, 2 to 7) versus the cold tier (one zstd-22 column segment per
 * region), and estimates what recompressing the hot chunks would still save.
 *
 * <p>Only file headers are read: the 32-byte .linear header plus the
 * Intercooler chunk table (about 13 KB), never the compressed data, so a scan
 * of a few thousand regions takes well under a second on an SSD. Scans run on
 * a low-priority daemon thread and the last result is cached.
 *
 * <p>Classification per file:
 * <ul>
 *   <li><b>cold</b>: every chunk is served from the cold segment,</li>
 *   <li><b>mixed</b>: a cold segment plus hot frames for chunks changed since
 *       the last recompression,</li>
 *   <li><b>hot</b>: hot frames only,</li>
 *   <li><b>legacy</b>: a .linear file that is not in the Intercooler format
 *       yet (stock LinearReader v1/v2); the recompressor converts these.</li>
 * </ul>
 */
public final class RegionTierScanner {

    private RegionTierScanner() {}

    /**
     * Cold size relative to hot size for the same chunks when the world has no
     * cold sample yet: 44.8 MB cold vs 70.6 MB hot on the 9,409-chunk
     * benchmark world.
     */
    static final double FALLBACK_COLD_TO_HOT = 44.8 / 70.6;
    /** Minimum raw bytes of cold segment data before its ratio is trusted. */
    static final long MIN_COLD_SAMPLE_RAW = 4L * 1024L * 1024L;
    /** A cached result younger than this is served without a rescan. */
    public static final long MAX_AGE_MS = 60_000L;

    /** One file's header facts. */
    record FileInfo(int kind, long fileBytes, int hotLevel, int hotChunks, int segmentChunks,
                    long hotRawBytes, long hotFrameBytes, long segmentBytes, long segmentRawBytes) {}

    static final int KIND_HOT = 0, KIND_MIXED = 1, KIND_COLD = 2, KIND_LEGACY = 3, KIND_EMPTY = 4;

    /** Aggregate result of one scan. */
    public record Result(long scannedAtMs, long elapsedMs,
                         int hotRegions, long hotBytes,
                         int mixedRegions, long mixedBytes,
                         int coldRegions, long coldBytes,
                         int legacyRegions, long legacyBytes,
                         int unreadable,
                         long hotChunks, long coldChunks,
                         long hotFrameBytes, long hotRawBytes,
                         long segmentBytes, long segmentRawBytes,
                         TreeMap<Integer, Integer> hotLevels,
                         double coldToHot, boolean coldRatioMeasured,
                         long estimatedSavingsBytes) {

        public int totalRegions() { return hotRegions + mixedRegions + coldRegions + legacyRegions; }
        public long totalBytes()  { return hotBytes + mixedBytes + coldBytes + legacyBytes; }

        /** Share of stored chunks that live in a cold segment, 0..1. */
        public double coldChunkShare() {
            long all = hotChunks + coldChunks;
            return all == 0 ? 0.0 : (double) coldChunks / all;
        }

        /** e.g. {@code L2 x40, L7 x12} for regions with hot frames. */
        public String hotLevelSummary() {
            if (hotLevels.isEmpty()) return "none";
            StringBuilder sb = new StringBuilder();
            hotLevels.forEach((level, count) -> {
                if (!sb.isEmpty()) sb.append(", ");
                sb.append('L').append(level).append(" x").append(count);
            });
            return sb.toString();
        }

        /** One line for the log. */
        public String logLine() {
            return String.format(Locale.ROOT,
                    "tiers: hot=%d (%s) mixed=%d (%s) cold=%d (%s) legacy=%d (%s) chunks cold=%.0f%% "
                            + "hotLevels=[%s] est.coldSavings=%s",
                    hotRegions, mb(hotBytes), mixedRegions, mb(mixedBytes), coldRegions, mb(coldBytes),
                    legacyRegions, mb(legacyBytes), coldChunkShare() * 100.0, hotLevelSummary(),
                    mb(estimatedSavingsBytes));
        }
    }

    private static volatile Result last;
    private static final AtomicBoolean SCANNING = new AtomicBoolean(false);

    /** Last finished scan, or {@code null} if none has completed yet. */
    @Nullable
    public static Result last() { return last; }

    public static boolean isScanning() { return SCANNING.get(); }

    /** Starts a background scan unless one is running or the cached result is fresh. */
    public static void refreshAsync(@Nullable Path worldRoot, long maxAgeMs) {
        if (worldRoot == null) return;
        Result r = last;
        if (r != null && System.currentTimeMillis() - r.scannedAtMs() < maxAgeMs) return;
        if (!SCANNING.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                last = scan(worldRoot);
            } catch (Throwable e) {
                IntercoolerRuntime.LOGGER.debug("[Intercooler] Tier scan failed: {}", e.toString());
            } finally {
                SCANNING.set(false);
            }
        }, "intercooler-tier-scan");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Scans every live .linear file under {@code worldRoot}. */
    public static Result scan(Path worldRoot) throws IOException {
        long startNs = System.nanoTime();
        List<Path> files = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(worldRoot)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".linear"))
                    .filter(Files::isRegularFile)
                    .forEach(files::add);
        }
        int[] regions = new int[4];
        long[] bytes = new long[4];
        int unreadable = 0;
        long hotChunks = 0, coldChunks = 0, hotFrame = 0, hotRaw = 0, seg = 0, segRaw = 0;
        TreeMap<Integer, Integer> levels = new TreeMap<>();
        java.util.Set<Path> seen = new java.util.HashSet<>();
        for (Path p : files) {
            FileInfo fi;
            try {
                fi = inspectCached(p, seen);
            } catch (IOException | RuntimeException e) {
                unreadable++;
                continue;
            }
            if (fi.kind() == KIND_EMPTY) continue;
            regions[fi.kind()]++;
            bytes[fi.kind()] += fi.fileBytes();
            hotChunks += fi.hotChunks();
            coldChunks += fi.segmentChunks();
            hotFrame += fi.hotFrameBytes();
            hotRaw += fi.hotRawBytes();
            seg += fi.segmentBytes();
            segRaw += fi.segmentRawBytes();
            if (fi.hotChunks() > 0 && fi.hotLevel() > 0) levels.merge(fi.hotLevel(), 1, Integer::sum);
        }
        INDEX.keySet().retainAll(seen);
        boolean measured = segRaw >= MIN_COLD_SAMPLE_RAW && seg > 0 && hotRaw > 0 && hotFrame > 0;
        double coldToHot = FALLBACK_COLD_TO_HOT;
        if (measured) {
            double coldPerRaw = (double) seg / segRaw;
            double hotPerRaw = (double) hotFrame / hotRaw;
            coldToHot = Math.min(1.0, coldPerRaw / hotPerRaw);
        }
        // Legacy files are counted at their whole size: the recompressor turns them cold too.
        long savings = estimateSavings(hotFrame, coldToHot) + estimateSavings(bytes[KIND_LEGACY], coldToHot);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        return new Result(System.currentTimeMillis(), elapsedMs,
                regions[KIND_HOT], bytes[KIND_HOT], regions[KIND_MIXED], bytes[KIND_MIXED],
                regions[KIND_COLD], bytes[KIND_COLD], regions[KIND_LEGACY], bytes[KIND_LEGACY],
                unreadable, hotChunks, coldChunks, hotFrame, hotRaw, seg, segRaw,
                levels, coldToHot, measured, savings);
    }

    static long estimateSavings(long hotCompressedBytes, double coldToHot) {
        if (hotCompressedBytes <= 0L) return 0L;
        return Math.max(0L, Math.round(hotCompressedBytes * (1.0 - coldToHot)));
    }

    /** File size + modification time a cached {@link FileInfo} was read at. */
    private record Indexed(long size, long modifiedMs, FileInfo info) {}

    /**
     * Incremental tier index (1.0.4): a file's headers are only read again when its size
     * or modification time changed. Every region write and cold pass replaces the file
     * through a rename, which updates both, so unchanged regions cost one stat call per
     * scan instead of opening the file (277 files every minute during pregen before).
     */
    private static final java.util.Map<Path, Indexed> INDEX = new java.util.concurrent.ConcurrentHashMap<>();

    static FileInfo inspectCached(Path p, java.util.Set<Path> seen) throws IOException {
        Path key = p.toAbsolutePath().normalize();
        seen.add(key);
        java.nio.file.attribute.BasicFileAttributes a =
                Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class);
        long size = a.size();
        long mod = a.lastModifiedTime().toMillis();
        Indexed cached = INDEX.get(key);
        if (cached != null && cached.size() == size && cached.modifiedMs() == mod) return cached.info();
        FileInfo fi = inspect(p);
        INDEX.put(key, new Indexed(size, mod, fi));
        return fi;
    }

    static int indexSize() { return INDEX.size(); }

    /** Reads one file's headers. */
    static FileInfo inspect(Path file) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size < 40) return new FileInfo(KIND_EMPTY, size, 0, 0, 0, 0, 0, 0, 0);
            ByteBuffer head = readAt(ch, 0, 32);
            head.getLong(); // signature
            byte version = head.get();
            head.getLong(); // newest timestamp
            int levelByte = head.get() & 0xFF;
            if (version != IcRegionCodec.IC_VERSION) {
                return new FileInfo(KIND_LEGACY, size, 0, 0, 0, 0, 0, 0, 0);
            }
            int level = levelByte >= 1 && levelByte <= 22 ? levelByte : 0;

            long pos = 32;
            ByteBuffer pre = readAt(ch, pos, 7);
            pre.get(); // tier
            pre.get(); // flags
            pre.getInt(); // dict id
            boolean embedded = pre.get() != 0;
            pos += 7;
            if (embedded) {
                int len = readAt(ch, pos, 4).getInt();
                if (len <= 0 || pos + 4 + len > size) throw new IOException("bad embedded dictionary");
                pos += 4L + len;
            }
            // Chunk table: up to 13 bytes per chunk.
            int tableMax = (int) Math.min(IcRegionCodec.CHUNKS * 13L, size - pos);
            ByteBuffer table = readAt(ch, pos, tableMax);
            int hot = 0, inSeg = 0;
            long hotRaw = 0, hotFrames = 0;
            for (int i = 0; i < IcRegionCodec.CHUNKS; i++) {
                int loc = table.get() & 0xFF;
                if (loc == IcRegionCodec.LOC_NONE) continue;
                if (loc > IcRegionCodec.LOC_FRAME) throw new IOException("bad chunk location");
                int raw = table.getInt();
                table.getInt(); // timestamp
                if (loc == IcRegionCodec.LOC_FRAME) {
                    hot++;
                    hotRaw += raw;
                    hotFrames += table.getInt();
                } else {
                    inSeg++;
                }
            }
            pos += table.position();
            int segCodec = readAt(ch, pos, 1).get() & 0xFF;
            long segBytes = 0, segRaw = 0;
            if (segCodec != IcRegionCodec.SEG_NONE) {
                ByteBuffer s = readAt(ch, pos + 1, 8);
                segRaw = s.getInt();
                segBytes = s.getInt();
            }
            int kind;
            if (hot == 0 && inSeg == 0) kind = KIND_HOT; // empty region still written in hot format
            else if (inSeg == 0) kind = KIND_HOT;
            else if (hot == 0) kind = KIND_COLD;
            else kind = KIND_MIXED;
            return new FileInfo(kind, size, level, hot, inSeg, hotRaw, hotFrames, segBytes, segRaw);
        } catch (java.nio.BufferUnderflowException e) {
            throw new IOException("truncated header", e);
        }
    }

    /**
     * Header facts the cold pass needs to decide whether a file still has work:
     * {@code ic} false means a legacy .linear file; {@code hot} holds the chunks
     * stored as hot frames; {@code present} every chunk the file holds.
     */
    record ChunkTable(boolean ic, int tier, int levelByte, java.util.BitSet hot, java.util.BitSet present,
                      long rawBytes, int pieces) {}

    /** Reads only the 32-byte header and the Intercooler chunk table. */
    static ChunkTable chunkTable(Path file) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            java.util.BitSet hot = new java.util.BitSet(IcRegionCodec.CHUNKS);
            java.util.BitSet present = new java.util.BitSet(IcRegionCodec.CHUNKS);
            if (size < 40) return new ChunkTable(false, 0, 0, hot, present, 0L, 0);
            ByteBuffer head = readAt(ch, 0, 32);
            head.getLong();
            byte version = head.get();
            head.getLong();
            int levelByte = head.get() & 0xFF;
            if (version != IcRegionCodec.IC_VERSION) return new ChunkTable(false, 0, levelByte, hot, present, 0L, 0);
            long pos = 32;
            ByteBuffer pre = readAt(ch, pos, 7);
            int tier = pre.get() & 0xFF;
            pre.get();
            pre.getInt();
            boolean embedded = pre.get() != 0;
            pos += 7;
            if (embedded) {
                int len = readAt(ch, pos, 4).getInt();
                if (len <= 0 || pos + 4 + len > size) throw new IOException("bad embedded dictionary");
                pos += 4L + len;
            }
            int tableMax = (int) Math.min(IcRegionCodec.CHUNKS * 13L, size - pos);
            ByteBuffer table = readAt(ch, pos, tableMax);
            long raw = 0L;
            for (int i = 0; i < IcRegionCodec.CHUNKS; i++) {
                int loc = table.get() & 0xFF;
                if (loc == IcRegionCodec.LOC_NONE) continue;
                if (loc > IcRegionCodec.LOC_FRAME) throw new IOException("bad chunk location");
                raw += Math.max(0, table.getInt());
                table.getInt();
                present.set(i);
                if (loc == IcRegionCodec.LOC_FRAME) {
                    hot.set(i);
                    table.getInt();
                }
            }
            // Pieces of the cold segment: none, one, or the count stored after the member table.
            int pieces = 0;
            long segment = pos + table.position();
            int codec = readAt(ch, segment, 1).get() & 0xFF;
            if (codec == IcRegionCodec.SEG_MULTI) {
                ByteBuffer bitmap = readAt(ch, segment + 9, IcRegionCodec.CHUNKS / 8);
                int members = 0;
                while (bitmap.hasRemaining()) members += Integer.bitCount(bitmap.get() & 0xFF);
                pieces = readAt(ch, segment + 9 + IcRegionCodec.CHUNKS / 8 + members * 4L, 1).get() & 0xFF;
            } else if (codec != IcRegionCodec.SEG_NONE) {
                pieces = 1;
            }
            return new ChunkTable(true, tier, levelByte, hot, present, raw, pieces);
        } catch (java.nio.BufferUnderflowException e) {
            throw new IOException("truncated header", e);
        }
    }

    private static ByteBuffer readAt(FileChannel ch, long pos, int len) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(len);
        while (b.hasRemaining()) {
            int n = ch.read(b, pos + b.position());
            if (n < 0) throw new IOException("unexpected end of file");
        }
        b.flip();
        return b;
    }

    static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.1fMB", bytes / (1024.0 * 1024.0));
    }

    static void resetForTest() { last = null; INDEX.clear(); }
}
