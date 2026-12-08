package com.ryanmichalak.intercooler.linear;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 1.0.5: the reserve kept for the game no longer exceeds the usual free heap. */
class ColdReserveTest {
    private static final long MB = 1024L * 1024L;

    @Test
    void ryansTenGigHeapLeavesRoomForAPart() {
        long max = 10720L * MB;
        long reserve = IdleRecompressor.coldReserveBytes(max);
        assertEquals(1340L, reserve / MB);
        // Ryan's log: 2434 MB free, the 64 MB-part pre-check needed 528 MB (1.0.3) / 464 MB (1.0.4+).
        assertTrue(2434L * MB - reserve >= 528L * MB);
    }

    @Test
    void reserveIsBetween512MbAnd2Gb() {
        assertEquals(512L, IdleRecompressor.coldReserveBytes(2048L * MB) / MB);
        assertEquals(2048L, IdleRecompressor.coldReserveBytes(32768L * MB) / MB);
    }
}
