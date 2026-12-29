package com.ryanmichalak.intercooler.linear;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** How many files a full-speed cold run packs at once. */
@Timeout(20)
class ColdGateTest {

    /** Starts one acquire on its own thread; returns whether it got through within a second. */
    private static boolean getsIn(ColdGate gate, int limit, long need, long usable) throws InterruptedException {
        Thread t = new Thread(() -> {
            try {
                gate.acquire(() -> limit, need, () -> usable);
            } catch (InterruptedException ignored) {
                // expected when the gate stays shut
            }
        });
        int before = gate.running();
        t.start();
        t.join(1000);
        t.interrupt();
        t.join();
        return gate.running() == before + 1;
    }

    @Test
    void stopsAtTheThreadLimit() throws Exception {
        ColdGate gate = new ColdGate();
        assertTrue(getsIn(gate, 2, 1, 100));
        assertTrue(getsIn(gate, 2, 1, 100));
        assertFalse(getsIn(gate, 2, 1, 100));
        gate.release(1);
        assertTrue(getsIn(gate, 2, 1, 100));
    }

    @Test
    void jobsMustFitInTheHeapTogether() throws Exception {
        ColdGate gate = new ColdGate();
        assertTrue(getsIn(gate, 8, 60, 100));
        assertFalse(getsIn(gate, 8, 60, 100));
        assertTrue(getsIn(gate, 8, 40, 100));
    }

    @Test
    void oneJobAlwaysRuns() throws Exception {
        ColdGate gate = new ColdGate();
        assertTrue(getsIn(gate, 0, 500, 100));
        gate.release(500);
        gate.awaitIdle();
    }

    @Test
    void aLowerLimitAppliesToTheNextFile() throws Exception {
        ColdGate gate = new ColdGate();
        AtomicInteger limit = new AtomicInteger(3);
        gate.acquire(limit::get, 1, () -> 100);
        gate.acquire(limit::get, 1, () -> 100);
        limit.set(1); // a player joined
        assertFalse(getsIn(gate, limit.get(), 1, 100));
    }

    @Test
    void threadCount() {
        assertEquals(5, IdleRecompressor.fullSpeedThreads(0, 6, false));
        assertEquals(1, IdleRecompressor.fullSpeedThreads(0, 1, false));
        assertEquals(1, IdleRecompressor.fullSpeedThreads(0, 6, true));
        assertEquals(3, IdleRecompressor.fullSpeedThreads(3, 6, false));
    }

    @Test
    void timeLeft() {
        assertEquals(-1, IdleRecompressor.remainingMs(0, 100, 10_000));
        assertEquals(-1, IdleRecompressor.remainingMs(3, 100, 60_000));
        assertEquals(60_000, IdleRecompressor.remainingMs(25, 100, 20_000));
    }
}
