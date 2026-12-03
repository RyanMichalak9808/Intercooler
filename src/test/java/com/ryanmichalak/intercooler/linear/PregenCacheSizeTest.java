package com.ryanmichalak.intercooler.linear;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 1.0.4: the pregen region cache scales with the heap instead of a fixed 8 slots. */
class PregenCacheSizeTest {
    private static final long GB = 1024L * 1024L * 1024L;

    @Test
    void scalesWithHeapBetween8And32() {
        assertEquals(8, DHPregenMonitor.pregenCacheSize(2L * GB));
        assertEquals(24, DHPregenMonitor.pregenCacheSize(12L * GB));
        assertEquals(32, DHPregenMonitor.pregenCacheSize(20L * GB));
        assertEquals(8, DHPregenMonitor.pregenCacheSize(Long.MAX_VALUE));
    }
}
