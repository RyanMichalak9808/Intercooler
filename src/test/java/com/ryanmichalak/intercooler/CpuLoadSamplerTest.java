package com.ryanmichalak.intercooler;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CpuLoadSamplerTest {

    @Test
    void deltaMathIsNormalisedByCores() {
        assertEquals(0.5, CpuLoadSampler.loadFromDelta(6_000_000_000L, 1_000_000_000L, 12), 1e-9);
        assertEquals(1.0, CpuLoadSampler.loadFromDelta(50_000_000_000L, 1_000_000_000L, 12), 1e-9);
        assertEquals(-1.0, CpuLoadSampler.loadFromDelta(1L, 0L, 12), 1e-9);
    }

    @Test
    void processLoadIsAvailableAfterTwoSamples() throws InterruptedException {
        CpuLoadSampler.resetForTest();
        CpuLoadSampler.tick();
        long end = System.nanoTime() + CpuLoadSampler.MIN_WINDOW_NS + 50_000_000L;
        long spin = 0;
        while (System.nanoTime() < end) spin += System.identityHashCode(new Object()); // burn some CPU
        assertTrue(spin != 42);
        CpuLoadSampler.tick();
        CpuLoadSampler.CpuLoad load = CpuLoadSampler.sample();
        assertTrue(load.hasProcess(), "process load should never be n/a after two samples: " + load);
        assertFalse(load.describe().startsWith("n/a"), load.describe());
        assertTrue(load.process() > 0.0, "a busy loop must show some load: " + load);
        assertEquals("cpu-time", load.processSource());
    }
}
