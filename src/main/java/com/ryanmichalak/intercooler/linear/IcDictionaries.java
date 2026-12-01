package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import com.ryanmichalak.intercooler.config.IntercoolerConfig;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;

/**
 * Zstd dictionaries for Intercooler hot frames.
 *
 * <p>Built-in dictionaries ship inside the mod jar and are never removed, so a
 * region only stores the 4-byte id of a built-in dictionary. Any other
 * dictionary (for example one trained for a single world) is embedded in every
 * region file that uses it, so a region file never depends on an outside file.
 */
public final class IcDictionaries {

    private IcDictionaries() {}

    /**
     * Built-in dictionaries: resource name under /assets/intercooler/dict/ and
     * the id region files store for it (CRC32 of the exact bytes).
     *
     * <p><b>Append only, never edit or remove an entry.</b> Hot frames written
     * with a dictionary can only be decoded with that exact dictionary, so every
     * release must keep shipping every dictionary any earlier release wrote. A
     * retrained dictionary gets a new file name (ttd-hot-v2.zdict, ...) and a new
     * line at the end; the last line is used for new frames. The pinned id makes
     * an accidental edit of a dictionary file fail loudly instead of silently
     * producing frames nothing else can read. IcDictionariesTest pins the
     * SHA-256 of each file as well.
     */
    record Builtin(String resource, int id) {}

    static final Builtin[] BUILTIN = {
            new Builtin("ttd-hot-v1.zdict", 0x75541109), // Intercooler 1.0.0
    };

    public record Dict(int id, byte[] bytes, boolean builtin) {}

    private static final Map<Integer, Dict> KNOWN = new ConcurrentHashMap<>();
    private static volatile Dict defaultDict;
    private static volatile boolean builtinsLoaded;

    private static final ThreadLocal<Map<Long, Object>> COMPRESSORS = ThreadLocal.withInitial(HashMap::new);
    private static final ThreadLocal<Map<Integer, Object>> DECOMPRESSORS = ThreadLocal.withInitial(HashMap::new);

    public static int idOf(byte[] dict) {
        CRC32 crc = new CRC32();
        crc.update(dict);
        int id = (int) crc.getValue();
        return id == 0 ? 1 : id;
    }

    private static void ensureBuiltins() {
        if (builtinsLoaded) return;
        synchronized (IcDictionaries.class) {
            if (builtinsLoaded) return;
            Dict first = null;
            for (Builtin b : BUILTIN) {
                String name = b.resource();
                try (InputStream in = IcDictionaries.class.getResourceAsStream("/assets/intercooler/dict/" + name)) {
                    if (in == null) {
                        IntercoolerRuntime.LOGGER.error("[Intercooler] Built-in dictionary {} is missing from the jar; "
                                + "regions that use it cannot be read.", name);
                        first = null;
                        continue;
                    }
                    byte[] bytes = in.readAllBytes();
                    if (idOf(bytes) != b.id()) {
                        IntercoolerRuntime.LOGGER.error("[Intercooler] Built-in dictionary {} has id {} but {} is pinned; "
                                + "it will not be used.", name, Integer.toHexString(idOf(bytes)), Integer.toHexString(b.id()));
                        first = null;
                        continue;
                    }
                    Dict d = new Dict(b.id(), bytes, true);
                    KNOWN.put(d.id(), d);
                    first = d; // the newest built-in (last listed) becomes the default
                } catch (IOException e) {
                    IntercoolerRuntime.LOGGER.error("[Intercooler] Could not read built-in dictionary {}: {}", name, e.toString());
                    first = null;
                }
            }
            defaultDict = first;
            builtinsLoaded = true;
        }
    }

    /** Dictionary used for new hot frames, or null when dictionaries are disabled or missing. */
    @Nullable
    public static Dict forNewFrames() {
        if (!IntercoolerConfig.isHotDictionaryEnabled()) return null;
        ensureBuiltins();
        return defaultDict;
    }

    @Nullable
    public static Dict byId(int id) {
        ensureBuiltins();
        return KNOWN.get(id);
    }

    /** Registers a dictionary read from a region file (embedded copy). */
    public static Dict registerEmbedded(byte[] bytes) {
        ensureBuiltins();
        int id = idOf(bytes);
        return KNOWN.computeIfAbsent(id, k -> new Dict(k, bytes, false));
    }

    static long compressFrame(@Nullable Dict dict, int level, byte[] dst, int dstOff, int dstLen,
                              byte[] src, int srcOff, int srcLen) {
        long key = ((long) (dict == null ? 0 : dict.id()) << 32) | (level & 0xFFFFFFFFL);
        Map<Long, Object> map = COMPRESSORS.get();
        Object ctx = map.get(key);
        if (ctx == null) {
            ctx = ZstdSupport.newDictCompressor(dict == null ? null : dict.bytes(), level);
            map.put(key, ctx);
        }
        return ZstdSupport.compressWith(ctx, dst, dstOff, dstLen, src, srcOff, srcLen);
    }

    static long decompressFrame(@Nullable Dict dict, byte[] dst, int dstOff, int dstLen,
                                byte[] src, int srcOff, int srcLen) {
        int key = dict == null ? 0 : dict.id();
        Map<Integer, Object> map = DECOMPRESSORS.get();
        Object ctx = map.get(key);
        if (ctx == null) {
            ctx = ZstdSupport.newDictDecompressor(dict == null ? null : dict.bytes());
            map.put(key, ctx);
        }
        return ZstdSupport.decompressWith(ctx, dst, dstOff, dstLen, src, srcOff, srcLen);
    }
}
