package com.ryanmichalak.intercooler.voxyserver;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import com.ryanmichalak.intercooler.linear.LinearChunkReader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * Shows VoxyServer's importer Intercooler region files under the names it knows.
 *
 * <p>The importer looks for {@code r.x.z.mca} and remembers finished regions by that name. An
 * Intercooler region is listed as the .mca file it stands for, and turned back into the real
 * .linear file wherever the file itself is looked at.
 */
public final class IntercoolerRegions {

    /**
     * The importer treats files under 8 KiB as cut off, because every .mca file starts with 8 KiB
     * of tables. A .linear file with a few chunks can be smaller, so this is added to its size.
     */
    public static final long SIZE_OFFSET = 8192L;

    private IntercoolerRegions() {}

    /** The files of a region folder, with each .linear region under its .mca name. */
    public static Stream<Path> list(Path folder) throws IOException {
        LinearChunkReader.flushOpenRegions(folder);
        Stream<Path> files = Files.list(folder);
        return files.map(file -> {
            String name = file.getFileName().toString();
            return name.startsWith("r.") && name.endsWith(".linear")
                    ? file.resolveSibling(name.substring(0, name.length() - ".linear".length()) + ".mca") : file;
        }).distinct().onClose(files::close);
    }

    /** The .linear file behind a listed region, or {@code path} itself if there is none. */
    public static Path realFile(Path path) {
        String name = path.getFileName().toString();
        if (!name.startsWith("r.") || !name.endsWith(".mca")) return path;
        Path linear = path.resolveSibling(name.substring(0, name.length() - ".mca".length()) + ".linear");
        return Files.isRegularFile(linear) ? linear : path;
    }

    public static boolean isLinear(Path path) {
        return path.getFileName().toString().endsWith(".linear");
    }

    static void warn(String message, Object... args) {
        IntercoolerRuntime.LOGGER.warn("[Intercooler] " + message, args);
    }
}
