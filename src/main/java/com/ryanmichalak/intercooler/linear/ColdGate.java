package com.ryanmichalak.intercooler.linear;

import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Decides how many cold jobs run at once: at most {@code limit} jobs, and only as many as
 * fit in the usable heap together. One job may always run, however big it is, because
 * the job itself checks the heap again before it allocates anything large.
 */
final class ColdGate {

    /** How often a waiting caller looks at the limit and the heap again. */
    private static final long RECHECK_MS = 500L;

    private int running = 0;
    private long reserved = 0L;
    /** Usable heap as read when nothing was running; readings taken later already include running jobs. */
    private long idleUsable = 0L;

    /** Waits for a free place. {@code limit} and {@code usableHeap} are read again on every check. */
    synchronized void acquire(IntSupplier limit, long need, LongSupplier usableHeap) throws InterruptedException {
        while (true) {
            if (running == 0) {
                idleUsable = usableHeap.getAsLong();
                break;
            }
            if (running < Math.max(1, limit.getAsInt()) && need <= idleUsable - reserved) break;
            wait(RECHECK_MS);
        }
        running++;
        reserved += need;
    }

    synchronized void release(long need) {
        running--;
        reserved -= need;
        notifyAll();
    }

    /** Waits until no job is running. */
    synchronized void awaitIdle() throws InterruptedException {
        while (running > 0) wait(RECHECK_MS);
    }

    synchronized int running() { return running; }
}
