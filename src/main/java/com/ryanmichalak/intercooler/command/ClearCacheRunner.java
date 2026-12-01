package com.ryanmichalak.intercooler.command;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import com.ryanmichalak.intercooler.linear.LinearRegionFile;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Implements /intercooler clear-cache.
 *
 * Frees the resident (in-RAM) chunk data for every open region file without
 * losing any data: dirty regions are flushed to disk first (blocking), then
 * every region's resident chunk bytes are released the same safe way the
 * automatic resident-trim pass already does — pinned/dirty/flushing regions
 * are simply skipped, never forced.
 *
 * Region objects stay in LinearRegionFile.ALL_OPEN and in Minecraft's own
 * RegionFileStorage caches; the next chunk access to a cleared region just
 * reloads lazily from disk, exactly like any other cold cache entry.
 */
public final class ClearCacheRunner {

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    private ClearCacheRunner() {}

    public static int start(CommandSourceStack source) {
        if (!RUNNING.compareAndSet(false, true)) {
            source.sendFailure(Component.literal(
                    "[Intercooler] clear-cache is already running."));
            return 0;
        }

        source.sendSuccess(() -> Component.literal(
                "§6[Intercooler] clear-cache starting - flushing dirty regions, then freeing resident RAM..."), false);

        Thread worker = new Thread(() -> {
            try {
                run(source);
            } finally {
                RUNNING.set(false);
            }
        }, "intercooler-clear-cache");
        worker.setDaemon(true);
        worker.start();
        return 1;
    }

    private static void run(CommandSourceStack source) {
        List<LinearRegionFile> dirtyRegions = new ArrayList<>();
        for (LinearRegionFile region : LinearRegionFile.ALL_OPEN) {
            if (region.isDirty()) {
                dirtyRegions.add(region);
            }
        }

        if (!dirtyRegions.isEmpty()) {
            try {
                IntercoolerRuntime.flushRegionsBlocking(dirtyRegions);
            } catch (IOException e) {
                IntercoolerRuntime.LOGGER.error("[Intercooler] clear-cache failed while flushing: {}", e.getMessage(), e);
                send(source, "§c[Intercooler] clear-cache failed while flushing dirty regions: " + e.getMessage());
                return;
            }
        }

        int evicted = IntercoolerRuntime.clearAllStorageCaches();

        send(source, "§a[Intercooler] clear-cache complete - flushed §f" + dirtyRegions.size()
                + "§a dirty region(s), evicted §f" + evicted
                + "§a region(s) from the cache entirely (pinned regions are left alone).");
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1000L) return bytes + " B";
        double value = bytes;
        String[] units = {"KB", "MB", "GB", "TB"};
        int unitIndex = -1;
        do {
            value /= 1000.0;
            unitIndex++;
        } while (value >= 1000.0 && unitIndex < units.length - 1);
        return String.format(java.util.Locale.ROOT, "%.2f %s", value, units[unitIndex]);
    }

    private static void send(CommandSourceStack source, String msg) {
        source.sendSuccess(() -> Component.literal(msg), false);
    }
}