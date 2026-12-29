package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import com.ryanmichalak.intercooler.IntercoolerStats;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Locale;

public final class ZstdSupport {

    private static final String EMBEDDED_JAR_RESOURCE = "/META-INF/intercooler-libs/zstd-jni.jar";
    private static volatile Bridge bridge;
    private static volatile ZstdUnavailableException unavailableException;
    private static volatile Throwable testFailure;

    private ZstdSupport() {
    }

    public static void ensureAvailable() {
        bridge();
    }

    static long compressBound(long srcSize) {
        return bridge().compressBound(srcSize);
    }

    static long compress(byte[] dst, byte[] src, int level) {
        return bridge().compress(dst, src, level);
    }

    static long compress(byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen, int level) {
        return bridge().compress(dst, dstOff, dstLen, src, srcOff, srcLen, level);
    }

    static long compressStream(byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen, int level) {
        return bridge().compressStream(dst, dstOff, dstLen, src, srcOff, srcLen, level, Bridge.STREAM_SLICE_BYTES);
    }

    static long compressStream(byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen,
                               int level, int sliceBytes) {
        return bridge().compressStream(dst, dstOff, dstLen, src, srcOff, srcLen, level, sliceBytes);
    }

    /**
     * Heavy (cold tier / backup) compression with bounded native memory: runs on a fresh
     * compression context whose match window is capped at {@code 2^windowLog} bytes
     * (0 = zstd's own choice for the level), and frees that context's native tables as soon
     * as the call returns. A thread-local context at level 20-22 would otherwise keep
     * 0.4-1.1 GB of native memory per worker thread alive for the rest of the session.
     * Output is a normal zstd frame that every decoder reads (windows up to 2^27 are always accepted).
     */
    static long compressStreamBounded(byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen,
                                      int level, int windowLog, int sliceBytes) {
        return bridge().compressStreamBounded(dst, dstOff, dstLen, src, srcOff, srcLen, level, windowLog, sliceBytes);
    }

    /**
     * Cold compression at levels 17 to 19 uses match tables of 2^20 entries (about 8 MB in total)
     * and a shorter search instead of zstd's own tables (about 80 MB at level 19). They stay mostly in the
     * CPU cache, which matters most with several files in flight. Levels 20 to 22 keep zstd's
     * own settings, for the smallest files. Any zstd decoder reads the result.
     */
    static final int COLD_TUNED_MIN_LEVEL = 17, COLD_TUNED_MAX_LEVEL = 19;
    static final int COLD_TABLE_LOG = 20, COLD_SEARCH_LOG = 5;

    /** Smallest and largest window logs accepted for cold compression. */
    static final int MIN_WINDOW_LOG = 20, MAX_WINDOW_LOG = 27;

    /** True if this zstd-jni build lets us cap the window (setWindowLog). */
    static boolean canCapWindow() {
        return bridge().compressCtxSetWindowLogHandle != null;
    }

    /** Thrown when the destination buffer was too small for the compressed frame; callers retry larger. */
    static final class DestinationTooSmallException extends IllegalStateException {
        DestinationTooSmallException() { super("[Intercooler] zstd output buffer too small"); }
    }

    static long decompressedSize(byte[] src) {
        return bridge().decompressedSize(src);
    }

    static long decompressedSize(byte[] src, int srcOff, int srcLen) {
        return bridge().decompressedSize(src, srcOff, srcLen);
    }

    static long decompress(byte[] dst, byte[] src) {
        return bridge().decompress(dst, src);
    }

    static long decompress(byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen) {
        return bridge().decompress(dst, dstOff, dstLen, src, srcOff, srcLen);
    }

    static boolean isError(long code) {
        return bridge().isError(code);
    }

    static String getErrorName(long code) {
        return bridge().getErrorName(code);
    }

    // ---------------------------------------------------------------------
    // Dictionary support (Intercooler hot frames). Uses plain reflection on the
    // isolated zstd-jni classes; each call is tiny next to the compression work.
    // ---------------------------------------------------------------------

    private static volatile DictHandles dictHandles;

    private record DictHandles(java.lang.reflect.Constructor<?> cctxCtor,
                               java.lang.reflect.Method cctxSetLevel,
                               java.lang.reflect.Method cctxLoadDict,
                               java.lang.reflect.Method cctxCompress,
                               java.lang.reflect.Constructor<?> dctxCtor,
                               java.lang.reflect.Method dctxLoadDict,
                               java.lang.reflect.Method dctxDecompress,
                               java.lang.reflect.Method train) {}

    private static DictHandles dictHandles() {
        DictHandles h = dictHandles;
        if (h != null) return h;
        synchronized (ZstdSupport.class) {
            if (dictHandles != null) return dictHandles;
            try {
                ClassLoader loader = bridge().loader;
                Class<?> zstd = Class.forName("com.github.luben.zstd.Zstd", true, loader);
                Class<?> cctx = Class.forName("com.github.luben.zstd.ZstdCompressCtx", true, loader);
                Class<?> dctx = Class.forName("com.github.luben.zstd.ZstdDecompressCtx", true, loader);
                h = new DictHandles(
                        cctx.getConstructor(),
                        cctx.getMethod("setLevel", int.class),
                        cctx.getMethod("loadDict", byte[].class),
                        cctx.getMethod("compressByteArray", byte[].class, int.class, int.class,
                                byte[].class, int.class, int.class),
                        dctx.getConstructor(),
                        dctx.getMethod("loadDict", byte[].class),
                        dctx.getMethod("decompressByteArray", byte[].class, int.class, int.class,
                                byte[].class, int.class, int.class),
                        zstd.getMethod("trainFromBuffer", byte[][].class, byte[].class));
                dictHandles = h;
                return h;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("[Intercooler] zstd-jni dictionary API unavailable", e);
            }
        }
    }

    private static RuntimeException dictFailure(String what, Throwable t) {
        Throwable cause = t instanceof java.lang.reflect.InvocationTargetException ite && ite.getCause() != null
                ? ite.getCause() : t;
        return new IllegalStateException("[Intercooler] zstd " + what + " failed: " + cause, cause);
    }

    /** Creates a compression context with {@code dict} (may be null) loaded at {@code level}. Not thread safe. */
    static Object newDictCompressor(byte[] dict, int level) {
        DictHandles h = dictHandles();
        try {
            Object ctx = h.cctxCtor().newInstance();
            h.cctxSetLevel().invoke(ctx, level);
            if (dict != null) h.cctxLoadDict().invoke(ctx, (Object) dict);
            return ctx;
        } catch (ReflectiveOperationException e) {
            throw dictFailure("dict compressor", e);
        }
    }

    static long compressWith(Object ctx, byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen) {
        try {
            return (int) dictHandles().cctxCompress().invoke(ctx, dst, dstOff, dstLen, src, srcOff, srcLen);
        } catch (ReflectiveOperationException e) {
            throw dictFailure("dict compress", e);
        }
    }

    /** Creates a decompression context with {@code dict} (may be null) loaded. Not thread safe. */
    static Object newDictDecompressor(byte[] dict) {
        DictHandles h = dictHandles();
        try {
            Object ctx = h.dctxCtor().newInstance();
            if (dict != null) h.dctxLoadDict().invoke(ctx, (Object) dict);
            return ctx;
        } catch (ReflectiveOperationException e) {
            throw dictFailure("dict decompressor", e);
        }
    }

    static long decompressWith(Object ctx, byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen) {
        try {
            return (int) dictHandles().dctxDecompress().invoke(ctx, dst, dstOff, dstLen, src, srcOff, srcLen);
        } catch (ReflectiveOperationException e) {
            throw dictFailure("dict decompress", e);
        }
    }

    /** Trains a zstd dictionary of at most {@code size} bytes. Returns null if training failed. */
    static byte[] trainDictionary(byte[][] samples, int size) {
        byte[] buf = new byte[size];
        try {
            long n = (long) dictHandles().train().invoke(null, samples, buf);
            if (n <= 0 || isError(n)) return null;
            return Arrays.copyOf(buf, (int) n);
        } catch (ReflectiveOperationException e) {
            throw dictFailure("dictionary training", e);
        }
    }

    private static Bridge bridge() {
        Throwable injectedFailure = testFailure;
        if (injectedFailure != null) {
            throw unavailable(injectedFailure);
        }

        Bridge current = bridge;
        if (current != null) {
            return current;
        }

        ZstdUnavailableException cachedFailure = unavailableException;
        if (cachedFailure != null) {
            throw cachedFailure;
        }

        synchronized (ZstdSupport.class) {
            injectedFailure = testFailure;
            if (injectedFailure != null) {
                throw unavailable(injectedFailure);
            }

            current = bridge;
            if (current == null) {
                ZstdUnavailableException priorFailure = unavailableException;
                if (priorFailure != null) {
                    throw priorFailure;
                }
                try {
                    current = loadBridge();
                    verifyBridgeWorks(current);
                    bridge = current;
                } catch (Throwable t) {
                    throw unavailable(t);
                }
            }
            return current;
        }
    }

    static void setTestFailure(Throwable failure) {
        testFailure = failure;
    }

    static void clearTestFailure() {
        testFailure = null;
        unavailableException = null;
        clearTestStreamingFailure();
    }

    private static ZstdUnavailableException unavailable(Throwable cause) {
        if (cause instanceof ZstdUnavailableException unavailable) {
            unavailableException = unavailable;
            return unavailable;
        }

        ZstdUnavailableException cached = unavailableException;
        if (cached != null && sameFailure(cached.getCause(), cause)) {
            return cached;
        }

        StringBuilder message = new StringBuilder(
                "[Intercooler] Fatal startup incompatibility: zstd-jni could not be initialized. "
                        + "Intercooler cannot safely load worlds because .linear region data would not be writable."
        );
        if (looksLikeAndroidFcl(cause)) {
            message.append(" Android/FCL runtime detected; the embedded zstd-jni library is not supported there.");
        }
        if (hasLinkageProblem(cause)) {
            message.append(" The zstd native library on this system does not match the bundled zstd-jni version.");
        }
        String nativeOverride = System.getProperty("ZstdNativePath");
        if (nativeOverride != null) {
            message.append(" A custom native library is being forced with -DZstdNativePath=")
                    .append(nativeOverride)
                    .append(" - remove that launcher/JVM argument or use a matching zstd-jni version.");
        }

        ZstdUnavailableException failure = new ZstdUnavailableException(message.toString(), cause);
        unavailableException = failure;
        return failure;
    }

    private static boolean sameFailure(Throwable left, Throwable right) {
        return left == right || (left != null && right != null
                && left.getClass() == right.getClass()
                && String.valueOf(left.getMessage()).equals(String.valueOf(right.getMessage())));
    }

    private static boolean looksLikeAndroidFcl(Throwable cause) {
        StringBuilder haystack = new StringBuilder();
        appendEnvHint(haystack, System.getProperty("java.vendor"));
        appendEnvHint(haystack, System.getProperty("java.vm.vendor"));
        appendEnvHint(haystack, System.getProperty("java.runtime.name"));
        appendEnvHint(haystack, System.getProperty("java.library.path"));
        appendEnvHint(haystack, System.getProperty("java.class.path"));

        Throwable current = cause;
        while (current != null) {
            appendEnvHint(haystack, current.getClass().getName());
            appendEnvHint(haystack, current.getMessage());
            current = current.getCause();
        }

        String normalized = haystack.toString().toLowerCase(Locale.ROOT);
        return normalized.contains("android")
                || normalized.contains("com.tungsten.fcl")
                || normalized.contains("fclauncher")
                || normalized.contains("pojav");
    }

    private static void appendEnvHint(StringBuilder haystack, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (!haystack.isEmpty()) {
            haystack.append(' ');
        }
        haystack.append(value);
    }

    // -------------------------------------------------------------------------
    // Streaming fallback + startup self-test
    // -------------------------------------------------------------------------

    /**
     * True once streaming compression has been switched off (self-test or runtime failure).
     * Held in memory only - never saved - so every game start re-checks from scratch.
     */
    private static volatile boolean streamingDisabled;
    private static volatile Throwable testStreamingFailure;

    /** Highest level used for one-shot compression when streaming is unavailable, to keep each native call short. */
    static final int FALLBACK_ONE_SHOT_MAX_LEVEL = 3;

    static boolean isStreamingSupported() {
        return !streamingDisabled;
    }

    static void setTestStreamingFailure(Throwable failure) {
        testStreamingFailure = failure;
    }

    static void clearTestStreamingFailure() {
        testStreamingFailure = null;
        streamingDisabled = false;
    }

    private static boolean hasLinkageProblem(Throwable t) {
        for (int depth = 0; t != null && depth < 8; depth++, t = t.getCause()) {
            if (t instanceof LinkageError || t instanceof UnsupportedOperationException) {
                return true;
            }
        }
        return false;
    }

    private static String rootCauseSummary(Throwable t) {
        Throwable root = t;
        for (int depth = 0; root.getCause() != null && depth < 8; depth++) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }

    private static synchronized void disableStreaming(Throwable cause) {
        if (streamingDisabled) return;
        streamingDisabled = true;
        IntercoolerRuntime.LOGGER.warn(
                "[Intercooler] zstd streaming compression is not available on this system ({}). "
                        + "Falling back to one-shot compression for this session; backups use a fast level "
                        + "while this is the case. This is re-checked on every game start.",
                rootCauseSummary(cause));
    }

    private static byte[] selfTestData() {
        byte[] data = new byte[96 * 1024];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) ((i * 31 + (i >> 7)) & 0x3F);
        }
        return data;
    }

    /** Throws if the data doesn't report the right size, decompress, or round-trip back to the original. */
    private static void requireRoundTrip(Bridge b, String label, byte[] compressed, int compressedLen,
                                         byte[] original) {
        long reportedSize = b.decompressedSize(compressed, 0, compressedLen);
        if (reportedSize != original.length) {
            throw new IllegalStateException("[Intercooler] zstd self-test failed (" + label
                    + "): decompressedSize reported " + reportedSize + ", expected " + original.length);
        }
        byte[] restored = new byte[original.length];
        long restoredLen = b.decompress(restored, 0, restored.length, compressed, 0, compressedLen);
        if (b.isError(restoredLen) || restoredLen != original.length || !Arrays.equals(restored, original)) {
            throw new IllegalStateException("[Intercooler] zstd self-test failed (" + label
                    + "): data did not survive a compress/decompress round trip.");
        }
    }

    /**
     * Runs once, the first time zstd is loaded (startup), on tiny data (a few milliseconds).
     * Part 1 must pass, otherwise startup is refused with a clear message: real compress,
     * decompressedSize and decompress - the exact calls every region read and write relies on.
     * Part 2 is optional: streaming compression in many small slices. If it fails the mod still works,
     * using one-shot compression instead (see disableStreaming).
     * Calls the Bridge directly, NOT the static wrappers, because those would re-enter bridge() while it is still loading.
     */
    private static void verifyBridgeWorks(Bridge b) {
        byte[] original = selfTestData();
        int level = 3;

        byte[] oneShot = new byte[(int) b.compressBound(original.length)];
        long oneShotLen = b.compress(oneShot, 0, oneShot.length, original, 0, original.length, level);
        if (b.isError(oneShotLen)) {
            throw new IllegalStateException("[Intercooler] zstd self-test failed: compress returned error "
                    + b.getErrorName(oneShotLen));
        }
        requireRoundTrip(b, "one-shot", oneShot, (int) oneShotLen, original);

        try {
            byte[] streamed = new byte[(int) b.compressBound(original.length)];
            long streamedLen = b.compressStreamNative(
                    streamed, 0, streamed.length, original, 0, original.length, level, 4096);
            requireRoundTrip(b, "streaming", streamed, (int) streamedLen, original);
        } catch (Throwable t) {
            disableStreaming(t);
        }
    }

    private static Bridge loadBridge() {
        try {
            Path extractedJar = extractEmbeddedJar();
            URLClassLoader loader = new URLClassLoader(
                    new URL[]{extractedJar.toUri().toURL()},
                    ZstdSupport.class.getClassLoader()
            );
            Class<?> zstdClass = Class.forName("com.github.luben.zstd.Zstd", true, loader);
            Class<?> compressCtxClass = Class.forName("com.github.luben.zstd.ZstdCompressCtx", true, loader);
            Class<?> decompressCtxClass = Class.forName("com.github.luben.zstd.ZstdDecompressCtx", true, loader);

            MethodHandles.Lookup lookup = MethodHandles.publicLookup();

            MethodHandle compressBoundHandle = lookup.unreflect(
                            zstdClass.getMethod("compressBound", long.class))
                    .asType(MethodType.methodType(long.class, long.class));
            MethodHandle decompressedSizeHandle = lookup.unreflect(
                            zstdClass.getMethod("decompressedSize", byte[].class))
                    .asType(MethodType.methodType(long.class, byte[].class));
            MethodHandle decompressedSizeSliceHandle = lookup.unreflect(
                            zstdClass.getMethod("decompressedSize", byte[].class, int.class, int.class))
                    .asType(MethodType.methodType(long.class, byte[].class, int.class, int.class));
            MethodHandle isErrorHandle = lookup.unreflect(
                            zstdClass.getMethod("isError", long.class))
                    .asType(MethodType.methodType(boolean.class, long.class));
            MethodHandle getErrorNameHandle = lookup.unreflect(
                            zstdClass.getMethod("getErrorName", long.class))
                    .asType(MethodType.methodType(String.class, long.class));
            MethodHandle compressCtxCtorHandle = lookup.unreflectConstructor(
                            compressCtxClass.getConstructor())
                    .asType(MethodType.methodType(Object.class));
            MethodHandle compressCtxSetLevelHandle = lookup.unreflect(
                            compressCtxClass.getMethod("setLevel", int.class))
                    .asType(MethodType.methodType(void.class, Object.class, int.class));
            MethodHandle compressCtxCompressByteArrayHandle = lookup.unreflect(
                            compressCtxClass.getMethod("compressByteArray",
                                    byte[].class, int.class, int.class,
                                    byte[].class, int.class, int.class))
                    .asType(MethodType.methodType(long.class, Object.class,
                            byte[].class, int.class, int.class,
                            byte[].class, int.class, int.class));
            MethodHandle decompressCtxCtorHandle = lookup.unreflectConstructor(
                            decompressCtxClass.getConstructor())
                    .asType(MethodType.methodType(Object.class));
            MethodHandle decompressCtxDecompressByteArrayHandle = lookup.unreflect(
                            decompressCtxClass.getMethod("decompressByteArray",
                                    byte[].class, int.class, int.class,
                                    byte[].class, int.class, int.class))
                    .asType(MethodType.methodType(long.class, Object.class,
                            byte[].class, int.class, int.class,
                            byte[].class, int.class, int.class));

            // Streaming compression - lets a single region's compress() call be broken into
            // several smaller native calls that together produce ONE continuous zstd frame
            // (identical output/ratio to one-shot compress()). This bounds how long any single
            // JNI call can hold a critical section on a large array, instead of one call
            // holding it for the ENTIRE region body (up to ~45MB+) at once.
            Class<?> endDirectiveClass = Class.forName("com.github.luben.zstd.EndDirective", true, loader);
            MethodHandle compressCtxStreamHandle = lookup.unreflect(
                            compressCtxClass.getMethod("compressByteBufferStream",
                                    java.nio.ByteBuffer.class, java.nio.ByteBuffer.class, endDirectiveClass))
                    .asType(MethodType.methodType(boolean.class, Object.class,
                            java.nio.ByteBuffer.class, java.nio.ByteBuffer.class, Object.class));
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object endDirectiveContinue = Enum.valueOf((Class<Enum>) endDirectiveClass.asSubclass(Enum.class), "CONTINUE");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object endDirectiveEnd = Enum.valueOf((Class<Enum>) endDirectiveClass.asSubclass(Enum.class), "END");

            MethodHandle compressCtxSetPledgedSrcSizeHandle = lookup.unreflect(
                            compressCtxClass.getMethod("setPledgedSrcSize", long.class))
                    .asType(MethodType.methodType(void.class, Object.class, long.class));

            MethodHandle compressCtxSetWindowLogHandle = null;
            try {
                compressCtxSetWindowLogHandle = lookup.unreflect(
                                compressCtxClass.getMethod("setWindowLog", int.class))
                        .asType(MethodType.methodType(void.class, Object.class, int.class));
            } catch (NoSuchMethodException e) {
                IntercoolerRuntime.LOGGER.warn("[Intercooler] This zstd-jni has no setWindowLog; cold compression "
                        + "cannot cap its match window and will use more native memory.");
            }
            MethodHandle compressCtxCloseHandle = lookup.unreflect(compressCtxClass.getMethod("close"))
                    .asType(MethodType.methodType(void.class, Object.class));

            IntercoolerRuntime.LOGGER.debug("[Intercooler] Loaded embedded zstd-jni from {}.", extractedJar);
            return new Bridge(
                    loader,
                    compressBoundHandle,
                    decompressedSizeHandle,
                    decompressedSizeSliceHandle,
                    isErrorHandle,
                    getErrorNameHandle,
                    compressCtxCtorHandle,
                    compressCtxSetLevelHandle,
                    compressCtxCompressByteArrayHandle,
                    compressCtxStreamHandle,
                    endDirectiveContinue,
                    endDirectiveEnd,
                    compressCtxSetPledgedSrcSizeHandle,
                    decompressCtxCtorHandle,
                    decompressCtxDecompressByteArrayHandle,
                    compressCtxSetWindowLogHandle,
                    compressCtxCloseHandle
            );
        } catch (ReflectiveOperationException | IOException e) {
            throw new IllegalStateException("[Intercooler] Failed to initialize embedded zstd-jni runtime.", e);
        }
    }

    private static Path extractEmbeddedJar() throws IOException {
        try (InputStream in = ZstdSupport.class.getResourceAsStream(EMBEDDED_JAR_RESOURCE)) {
            if (in == null) {
                throw new IOException("[Intercooler] Missing embedded zstd-jni resource: " + EMBEDDED_JAR_RESOURCE);
            }
            Path tempDir = Files.createTempDirectory("intercooler-zstd");
            Path jarPath = tempDir.resolve("zstd-jni.jar");
            Files.copy(in, jarPath, StandardCopyOption.REPLACE_EXISTING);
            tempDir.toFile().deleteOnExit();
            jarPath.toFile().deleteOnExit();
            return jarPath;
        }
    }

    public static final class ZstdUnavailableException extends IllegalStateException {

        private ZstdUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class Bridge {
        /** Per-call cap on how much source data one native compress call is fed at once. */
        private static final int STREAM_SLICE_BYTES = 4 * 1024 * 1024; // 4MB

        @SuppressWarnings("unused")
        private final URLClassLoader loader;
        private final MethodHandle compressBoundHandle;
        private final MethodHandle decompressedSizeHandle;
        private final MethodHandle decompressedSizeSliceHandle;
        private final MethodHandle isErrorHandle;
        private final MethodHandle getErrorNameHandle;
        private final MethodHandle compressCtxCtorHandle;
        private final MethodHandle compressCtxSetLevelHandle;
        private final MethodHandle compressCtxCompressByteArrayHandle;
        private final MethodHandle compressCtxStreamHandle;
        private final Object endDirectiveContinue;
        private final Object endDirectiveEnd;
        private final MethodHandle compressCtxSetPledgedSrcSizeHandle;
        private final MethodHandle decompressCtxCtorHandle;
        private final MethodHandle decompressCtxDecompressByteArrayHandle;
        /** Null when the zstd-jni build has no setWindowLog. */
        final MethodHandle compressCtxSetWindowLogHandle;
        private final MethodHandle compressCtxCloseHandle;
        private final ThreadLocal<CompressContextState> compressContexts;
        private final ThreadLocal<Object> decompressContexts;

        private Bridge(URLClassLoader loader,
                       MethodHandle compressBoundHandle,
                       MethodHandle decompressedSizeHandle,
                       MethodHandle decompressedSizeSliceHandle,
                       MethodHandle isErrorHandle,
                       MethodHandle getErrorNameHandle,
                       MethodHandle compressCtxCtorHandle,
                       MethodHandle compressCtxSetLevelHandle,
                       MethodHandle compressCtxCompressByteArrayHandle,
                       MethodHandle compressCtxStreamHandle,
                       Object endDirectiveContinue,
                       Object endDirectiveEnd,
                       MethodHandle compressCtxSetPledgedSrcSizeHandle,
                       MethodHandle decompressCtxCtorHandle,
                       MethodHandle decompressCtxDecompressByteArrayHandle,
                       MethodHandle compressCtxSetWindowLogHandle,
                       MethodHandle compressCtxCloseHandle) {
            this.loader = loader;
            this.compressBoundHandle = compressBoundHandle;
            this.decompressedSizeHandle = decompressedSizeHandle;
            this.decompressedSizeSliceHandle = decompressedSizeSliceHandle;
            this.isErrorHandle = isErrorHandle;
            this.getErrorNameHandle = getErrorNameHandle;
            this.compressCtxCtorHandle = compressCtxCtorHandle;
            this.compressCtxSetLevelHandle = compressCtxSetLevelHandle;
            this.compressCtxCompressByteArrayHandle = compressCtxCompressByteArrayHandle;
            this.compressCtxStreamHandle = compressCtxStreamHandle;
            this.endDirectiveContinue = endDirectiveContinue;
            this.endDirectiveEnd = endDirectiveEnd;
            this.compressCtxSetPledgedSrcSizeHandle = compressCtxSetPledgedSrcSizeHandle;
            this.decompressCtxCtorHandle = decompressCtxCtorHandle;
            this.decompressCtxDecompressByteArrayHandle = decompressCtxDecompressByteArrayHandle;
            this.compressCtxSetWindowLogHandle = compressCtxSetWindowLogHandle;
            this.compressCtxCloseHandle = compressCtxCloseHandle;
            this.compressContexts = ThreadLocal.withInitial(this::newCompressContextState);
            this.decompressContexts = ThreadLocal.withInitial(this::newDecompressContext);
        }

        private long compressBound(long srcSize) {
            try {
                return (long) compressBoundHandle.invokeExact(srcSize);
            } catch (Throwable t) {
                throw wrap("compressBound", t);
            }
        }

        private long compress(byte[] dst, byte[] src, int level) {
            return compress(dst, 0, dst.length, src, 0, src.length, level);
        }

        private long compress(byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen, int level) {
            CompressContextState state = compressContexts.get();
            state.applyLevel(level);
            try {
                return (long) compressCtxCompressByteArrayHandle.invokeExact(
                        state.context, dst, dstOff, dstLen, src, srcOff, srcLen);
            } catch (Throwable t) {
                throw wrap("compressByteArray", t);
            }
        }


        /**
         * Same output as {@link #compress}, but fed to the native encoder in bounded-size
         * slices instead of one call covering the whole source. Produces one continuous zstd
         * frame - identical ratio/output to one-shot compress() - just spread across several
         * smaller native calls, so no single call can hold a JNI critical section open for
         * the full duration a very large region body would otherwise require.
         */
        private long compressStream(byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen, int level, int sliceBytes) {
            // Uses streaming. If the native library can't do it, switch streaming off (logged once)
            // and redo this compression with plain one-shot compress() at the same level.
            if (!streamingDisabled) {
                try {
                    return compressStreamNative(dst, dstOff, dstLen, src, srcOff, srcLen, level, sliceBytes);
                } catch (IllegalStateException e) {
                    if (!hasLinkageProblem(e)) throw e;
                    disableStreaming(e);
                    compressContexts.remove(); // drop any half-finished frame state
                }
            }
            return compress(dst, dstOff, dstLen, src, srcOff, srcLen, level);
        }

        private long compressStreamNative(byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen, int level, int sliceBytes) {
            CompressContextState state = compressContexts.get();
            state.applyLevel(level);
            return streamInto(state.context, dst, dstOff, dstLen, src, srcOff, srcLen, sliceBytes);
        }

        private long compressStreamBounded(byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen,
                                           int level, int windowLog, int sliceBytes) {
            Object ctx;
            try {
                ctx = compressCtxCtorHandle.invokeExact();
            } catch (Throwable t) {
                throw wrap("ZstdCompressCtx constructor", t);
            }
            try {
                try {
                    compressCtxSetLevelHandle.invokeExact(ctx, level);
                    if (windowLog > 0 && compressCtxSetWindowLogHandle != null) {
                        compressCtxSetWindowLogHandle.invokeExact(ctx,
                                Math.max(MIN_WINDOW_LOG, Math.min(MAX_WINDOW_LOG, windowLog)));
                    }
                    if (level >= COLD_TUNED_MIN_LEVEL && level <= COLD_TUNED_MAX_LEVEL) tuneColdSearch(ctx);
                } catch (Throwable t) {
                    throw wrap("setLevel/setWindowLog", t);
                }
                if (!streamingDisabled) {
                    try {
                        return streamInto(ctx, dst, dstOff, dstLen, src, srcOff, srcLen, sliceBytes);
                    } catch (IllegalStateException e) {
                        if (!hasLinkageProblem(e)) throw e;
                        disableStreaming(e);
                        return compress(dst, dstOff, dstLen, src, srcOff, srcLen,
                                Math.min(level, FALLBACK_ONE_SHOT_MAX_LEVEL));
                    }
                }
                return compress(dst, dstOff, dstLen, src, srcOff, srcLen, Math.min(level, FALLBACK_ONE_SHOT_MAX_LEVEL));
            } finally {
                try {
                    compressCtxCloseHandle.invokeExact(ctx);
                } catch (Throwable t) {
                    IntercoolerRuntime.LOGGER.debug("[Intercooler] Could not free zstd context: {}", t.toString());
                }
            }
        }

        /** Shrinks the match finder's tables; see {@link #COLD_TABLE_LOG}. Skipped if zstd-jni lacks the setters. */
        private static void tuneColdSearch(Object ctx) {
            try {
                Class<?> c = ctx.getClass();
                c.getMethod("setChainLog", int.class).invoke(ctx, COLD_TABLE_LOG);
                c.getMethod("setHashLog", int.class).invoke(ctx, COLD_TABLE_LOG);
                c.getMethod("setSearchLog", int.class).invoke(ctx, COLD_SEARCH_LOG);
            } catch (ReflectiveOperationException | RuntimeException e) {
                IntercoolerRuntime.LOGGER.debug("[Intercooler] Cold search tuning unavailable: {}", e.toString());
            }
        }

        private long streamInto(Object context, byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen,
                                int sliceBytes) {
            try {
                Throwable injectedStreamingFailure = testStreamingFailure;
                if (injectedStreamingFailure != null) throw injectedStreamingFailure;
                java.nio.ByteBuffer dstBuf = java.nio.ByteBuffer.wrap(dst, dstOff, dstLen);
                java.nio.ByteBuffer srcBuf = java.nio.ByteBuffer.wrap(src, srcOff, srcLen);
                int fullLimit = srcOff + srcLen;

                // Tell zstd the total size up front so the frame header records it, exactly like
                // one-shot compress() does. Without this, decompressedSize() can't size the
                // buffer on the read path. Must equal the total bytes fed below.
                compressCtxSetPledgedSrcSizeHandle.invokeExact(context, (long) srcLen);

                long[] sliceTimingsNs = (IntercoolerStats.isEnabled() && sliceBytes >= STREAM_SLICE_BYTES) ? new long[64] : null;
                int sliceIndex = 0;
                while (srcBuf.position() < fullLimit) {
                    int sliceLimit = Math.min(srcBuf.position() + Math.max(4096, sliceBytes), fullLimit);
                    srcBuf.limit(sliceLimit);
                    long sliceStartNs = sliceTimingsNs != null ? System.nanoTime() : 0L;
                    boolean ignoredContinueFlush = (boolean) compressCtxStreamHandle.invokeExact(
                            context, dstBuf, srcBuf, endDirectiveContinue);
                    if (!dstBuf.hasRemaining()) throw new DestinationTooSmallException();
                    if (sliceTimingsNs != null && sliceIndex < sliceTimingsNs.length) {
                        sliceTimingsNs[sliceIndex++] = System.nanoTime() - sliceStartNs;
                    }
                    srcBuf.limit(fullLimit);
                }
                if (sliceTimingsNs != null && sliceIndex > 0) {
                    logSliceTimingsIfSlow(sliceTimingsNs, sliceIndex);
                }

                srcBuf.limit(srcBuf.position());
                boolean flushed = (boolean) compressCtxStreamHandle.invokeExact(
                        context, dstBuf, srcBuf, endDirectiveEnd);
                while (!flushed) {
                    if (!dstBuf.hasRemaining()) throw new DestinationTooSmallException();
                    flushed = (boolean) compressCtxStreamHandle.invokeExact(
                            context, dstBuf, srcBuf, endDirectiveEnd);
                }

                return dstBuf.position() - dstOff;
            } catch (DestinationTooSmallException e) {
                throw e;
            } catch (Throwable t) {
                throw wrap("compressByteBufferStream", t);
            }
        }


        /**
         * Logs a per-slice timing breakdown ONLY when at least one slice took noticeably
         * longer than the rest - this tells us whether a slow compressStream() call is caused
         * by ONE outlier native call (pointing at a discrete external event at that moment)
         * or by every slice being uniformly slow (pointing at a sustained condition across
         * the whole operation). Deliberately separate from the existing slow-save warning,
         * which only reports the aggregate total.
         */
        private void logSliceTimingsIfSlow(long[] timingsNs, int count) {
            long maxNs = 0L;
            long sumNs = 0L;
            int maxIndex = -1;
            for (int i = 0; i < count; i++) {
                sumNs += timingsNs[i];
                if (timingsNs[i] > maxNs) {
                    maxNs = timingsNs[i];
                    maxIndex = i;
                }
            }
            if (sumNs < 1_000_000_000L) return; // only log if the whole call was >= 1s total

            double maxShareOfTotal = (double) maxNs / sumNs;
            StringBuilder sb = new StringBuilder();
            sb.append("[Intercooler] compressStream slice timing - ")
                    .append(count).append(" slices, total=")
                    .append(sumNs / 1_000_000L).append("ms, slowest=slice#")
                    .append(maxIndex).append(" (").append(maxNs / 1_000_000L)
                    .append("ms, ").append(String.format(java.util.Locale.ROOT, "%.0f", maxShareOfTotal * 100))
                    .append("% of total), all slices(ms)=[");
            for (int i = 0; i < count; i++) {
                if (i > 0) sb.append(',');
                sb.append(timingsNs[i] / 1_000_000L);
            }
            sb.append(']');
            IntercoolerRuntime.LOGGER.warn(sb.toString());
        }

        private long decompressedSize(byte[] src) {
            try {
                return (long) decompressedSizeHandle.invokeExact(src);
            } catch (Throwable t) {
                throw wrap("decompressedSize", t);
            }
        }

        private long decompressedSize(byte[] src, int srcOff, int srcLen) {
            try {
                return (long) decompressedSizeSliceHandle.invokeExact(src, srcOff, srcLen);
            } catch (Throwable t) {
                throw wrap("decompressedSize", t);
            }
        }

        private long decompress(byte[] dst, byte[] src) {
            return decompress(dst, 0, dst.length, src, 0, src.length);
        }

        private long decompress(byte[] dst, int dstOff, int dstLen, byte[] src, int srcOff, int srcLen) {
            Object context = decompressContexts.get();
            try {
                return (long) decompressCtxDecompressByteArrayHandle.invokeExact(
                        context, dst, dstOff, dstLen, src, srcOff, srcLen);
            } catch (Throwable t) {
                throw wrap("decompressByteArray", t);
            }
        }

        private boolean isError(long code) {
            try {
                return (boolean) isErrorHandle.invokeExact(code);
            } catch (Throwable t) {
                throw wrap("isError", t);
            }
        }

        private String getErrorName(long code) {
            try {
                return (String) getErrorNameHandle.invokeExact(code);
            } catch (Throwable t) {
                throw wrap("getErrorName", t);
            }
        }

        private CompressContextState newCompressContextState() {
            try {
                return new CompressContextState(compressCtxCtorHandle.invokeExact());
            } catch (Throwable t) {
                throw wrap("ZstdCompressCtx constructor", t);
            }
        }

        private Object newDecompressContext() {
            try {
                return decompressCtxCtorHandle.invokeExact();
            } catch (Throwable t) {
                throw wrap("ZstdDecompressCtx constructor", t);
            }
        }

        private static IllegalStateException wrap(String what, Throwable cause) {
            return new IllegalStateException("[Intercooler] Embedded zstd-jni call failed: " + what + ".", cause);
        }

        private final class CompressContextState {
            private final Object context;
            private int level = Integer.MIN_VALUE;

            private CompressContextState(Object context) {
                this.context = context;
            }

            private void applyLevel(int nextLevel) {
                if (level == nextLevel) return;
                try {
                    compressCtxSetLevelHandle.invokeExact(context, nextLevel);
                } catch (Throwable t) {
                    throw wrap("setLevel", t);
                }
                level = nextLevel;
            }
        }
    }
}
