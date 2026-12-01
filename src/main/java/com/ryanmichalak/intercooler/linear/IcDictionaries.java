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

    /** Built-in dictionaries, resource names under /assets/intercooler/dict/. Append only. */
    private static final String[] BUILTIN = {"ttd-hot-v1.zdict"};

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
            for (String name : BUILTIN) {
                try (InputStream in = IcDictionaries.class.getResourceAsStream("/assets/intercooler/dict/" + name)) {
                    if (in == null) {
                        IntercoolerRuntime.LOGGER.warn("[Intercooler] Built-in dictionary {} is missing from the jar.", name);
                        continue;
                    }
                    byte[] bytes = in.readAllBytes();
                    Dict d = new Dict(idOf(bytes), bytes, true);
                    KNOWN.put(d.id(), d);
                    first = d; // the newest built-in (last listed) becomes the default
                } catch (IOException e) {
                    IntercoolerRuntime.LOGGER.warn("[Intercooler] Could not read built-in dictionary {}: {}", name, e.toString());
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
