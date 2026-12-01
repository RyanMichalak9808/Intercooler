package com.ryanmichalak.intercooler.linear;

import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Serializes every replacement of a region file on disk and counts them.
 *
 * <p>Hot flushes and cold recompression both write a temp file and rename it
 * over the region. Both do the rename while holding this per-path lock and bump
 * the generation. Cold recompression remembers the generation it read and only
 * swaps its result in if nothing replaced the file in the meantime, so a burst
 * of saves (for example from Chunky) can never be overwritten by an older,
 * recompressed copy.
 */
public final class RegionFileGuard {

    private RegionFileGuard() {}

    public static final class Entry {
        public final ReentrantLock lock = new ReentrantLock();
        private volatile long generation;

        public long generation() { return generation; }

        /** Call while holding {@link #lock}, right after the file was replaced. */
        public void bump() { generation++; }
    }

    private static final ConcurrentHashMap<Path, Entry> ENTRIES = new ConcurrentHashMap<>();

    public static Entry of(Path path) {
        return ENTRIES.computeIfAbsent(path.toAbsolutePath().normalize(), p -> new Entry());
    }
}
