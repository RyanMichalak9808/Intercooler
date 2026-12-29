package com.ryanmichalak.intercooler.voxyserver;

import com.ryanmichalak.intercooler.HeapGauge;
import com.ryanmichalak.intercooler.linear.IdleRecompressor;
import com.ryanmichalak.intercooler.linear.LinearChunkReader;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Feeds one .linear region to VoxyServer's importer.
 *
 * <p>The calling thread unpacks the region; several workers turn its chunks into LODs with
 * VoxyServer's own {@code importChunk}. VoxyServer keeps the sections a thread has changed in a
 * per-thread list, so every worker opens and saves its own.
 */
public final class RegionLodImport {

    /** Chunks are handed out in squares of 4 x 4, so that most LOD sections are written once instead of per chunk. */
    private static final int TILE = 4;
    private static final int TILES = (32 / TILE) * (32 / TILE);

    /** Heap one 32 x 32 x 32 LOD section takes. */
    private static final long SECTION_BYTES = 256L << 10;

    /** Set on the threads of this import: how many changed sections to collect before writing them. */
    private static final ThreadLocal<Integer> BATCH = new ThreadLocal<>();

    private static final ThreadPoolExecutor POOL = pool();

    /** VoxyServer's methods, looked up once. Its classes are not public, so this can't be plain Java. */
    private record Calls(MethodHandle importChunk, MethodHandle begin, MethodHandle save, MethodHandle end,
                         MethodHandle onUpdate) {}

    private static volatile Calls calls;

    private record Job(int index, byte[] nbt) {}

    private static final List<Job> DONE = List.of();

    /** Whether VoxyServer should wait with writing the {@code sections} it has collected on this thread. */
    public static boolean collectMore(int sections) {
        Integer batch = BATCH.get();
        return batch != null && sections < batch;
    }

    private RegionLodImport() {}

    private static ThreadPoolExecutor pool() {
        int most = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
        AtomicInteger number = new AtomicInteger();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(most, most, 10L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "intercooler-lod-import-" + number.incrementAndGet());
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** All cores but one on an empty server, a quarter of them while somebody plays. */
    private static int workers(ServerLevel level) {
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(1, level.getServer().getPlayerCount() == 0 ? cores - 1 : cores / 4);
    }

    /**
     * @param chunkDone raises the importer's chunk counter and returns the new value
     * @throws IOException if the file or any of its chunks can't be read. The other chunks are
     *                     imported all the same; VoxyServer then reports the region as failed.
     */
    public static void run(Object importer, ServerLevel level, Path file, Object update, Object storage,
                           BooleanSupplier cancelled, java.util.function.IntSupplier chunkDone) throws IOException {
        Calls c = calls(importer, update, storage);
        String[] name = file.getFileName().toString().split("\\.");
        int baseX = Integer.parseInt(name[1]) * 32;
        int baseZ = Integer.parseInt(name[2]) * 32;
        boolean hasSky = level.dimensionType().hasSkyLight();

        int budgetKb = (int) (Math.max(64L << 20, Math.min(256L << 20, HeapGauge.maxHeap() / 24L)) >> 10);
        Semaphore room = new Semaphore(budgetKb);
        LinkedBlockingQueue<List<Job>> jobs = new LinkedBlockingQueue<>();
        Object lock = new Object();
        List<Throwable> failures = new ArrayList<>();
        AtomicInteger failed = new AtomicInteger();

        int count = workers(level);
        int batch = (int) Math.max(64L, Math.min(384L, HeapGauge.maxHeap() / 10L / SECTION_BYTES / count));
        Runnable worker = () -> {
            boolean open = false;
            BATCH.set(batch);
            try {
                c.begin.invoke(storage);
                open = true;
                for (List<Job> tile; (tile = jobs.take()) != DONE; ) {
                    for (Job job : tile) {
                        try {
                            if (cancelled.getAsBoolean()) continue;
                            int x = baseX + (job.index & 31);
                            int z = baseZ + (job.index >> 5);
                            CompoundTag chunk = NbtIo.read(new DataInputStream(new ByteArrayInputStream(job.nbt)));
                            if (isFull(chunk)) ChunkRelight.addMissingLight(chunk, hasSky);
                            if ((boolean) c.importChunk.invoke(importer, chunk, x, z, storage)) {
                                synchronized (lock) {
                                    int done = chunkDone.getAsInt();
                                    c.onUpdate.invoke(update, done, done);
                                }
                            }
                        } catch (Throwable t) {
                            if (cancelled.getAsBoolean()) continue;
                            failed.incrementAndGet();
                            IntercoolerRegions.warn("Could not make LODs for a chunk of {}: {}", file.getFileName(), t.toString());
                            synchronized (lock) { if (failures.isEmpty()) failures.add(t); }
                        } finally {
                            room.release(cost(job, budgetKb));
                        }
                    }
                    if (!cancelled.getAsBoolean()) c.save.invoke(storage, true);
                }
            } catch (Throwable t) {
                synchronized (lock) { failures.add(t); }
                failed.incrementAndGet();
            } finally {
                BATCH.remove();
                if (open) {
                    try {
                        c.end.invoke(storage);
                    } catch (Throwable t) {
                        synchronized (lock) { failures.add(t); }
                        failed.incrementAndGet();
                    }
                }
            }
        };

        List<Future<?>> running = new ArrayList<>(count);
        for (int i = 0; i < count; i++) running.add(POOL.submit(worker));
        IOException readFailure = null;
        List<List<Job>> tiles = new ArrayList<>(TILES);
        for (int i = 0; i < TILES; i++) tiles.add(new ArrayList<>(TILE * TILE));
        try {
            IdleRecompressor.notifyIO(); // keeps automatic cold packing from replacing files meanwhile
            LinearChunkReader.forEachChunk(file, (index, nbt) -> {
                Job job = new Job(index, nbt);
                boolean fits = room.tryAcquire(cost(job, budgetKb));
                if (!fits) handOut(tiles, jobs); // unfinished squares may hold all the room
                // A worker that died can't give its room back, so look up from the wait now and then.
                while (!fits && !acquire(room, cost(job, budgetKb))) {
                    if (cancelled.getAsBoolean()) break;
                    if (running.stream().allMatch(Future::isDone)) throw new IOException("all LOD workers stopped");
                }
                if (cancelled.getAsBoolean()) throw new Stopped();
                int t = (index & 31) / TILE + (index >> 5) / TILE * (32 / TILE);
                List<Job> tile = tiles.get(t);
                tile.add(job);
                if (tile.size() == TILE * TILE) {
                    jobs.add(tile);
                    tiles.set(t, new ArrayList<>());
                }
            });
            handOut(tiles, jobs);
        } catch (Stopped e) {
            // VoxyServer checks for the cancellation itself right after this.
        } catch (IOException | RuntimeException e) {
            readFailure = new IOException("Could not read " + file.getFileName() + ": " + e.getMessage(), e);
        } finally {
            for (int i = 0; i < count; i++) jobs.add(DONE);
            for (Future<?> f : running) waitFor(f);
        }
        if (readFailure != null) throw readFailure;
        if (failed.get() > 0) throw new IOException(failed.get() + " chunk(s) of " + file.getFileName() + " failed", failures.getFirst());
    }

    private static void handOut(List<List<Job>> tiles, LinkedBlockingQueue<List<Job>> jobs) {
        for (int i = 0; i < tiles.size(); i++) {
            if (tiles.get(i).isEmpty()) continue;
            jobs.add(tiles.get(i));
            tiles.set(i, new ArrayList<>(TILE * TILE));
        }
    }

    private static final class Stopped extends IOException {
        Stopped() { super("cancelled"); }
    }

    private static int cost(Job job, int budgetKb) {
        return Math.min(budgetKb, 1 + (job.nbt.length >> 10));
    }

    private static boolean acquire(Semaphore room, int kb) throws IOException {
        try {
            return room.tryAcquire(kb, 1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    private static void waitFor(Future<?> f) {
        boolean interrupted = false;
        while (true) {
            try {
                f.get();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            } catch (java.util.concurrent.ExecutionException e) {
                break; // workers record their own failures
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static boolean isFull(CompoundTag chunk) {
        String status = chunk.getStringOr("Status", chunk.getStringOr("status", ""));
        return status.equals("minecraft:full") || status.equals("full");
    }

    private static Calls calls(Object importer, Object update, Object storage) throws IOException {
        Calls c = calls;
        if (c != null) return c;
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Class<?> updateType = Class.forName("me.cortex.voxy.commonImpl.importers.IDataImporter$IUpdateCallback",
                    false, importer.getClass().getClassLoader());
            c = new Calls(
                    find(lookup, importer.getClass(), "importChunk", CompoundTag.class, int.class, int.class, storage.getClass()),
                    find(lookup, storage.getClass(), "beginImport"),
                    find(lookup, storage.getClass(), "saveImport", boolean.class),
                    find(lookup, storage.getClass(), "endImport"),
                    find(lookup, updateType, "onUpdate", int.class, int.class));
            calls = c;
            return c;
        } catch (ReflectiveOperationException e) {
            throw new IOException("This VoxyServer version works differently inside: " + e, e);
        }
    }

    private static MethodHandle find(MethodHandles.Lookup lookup, Class<?> owner, String name, Class<?>... types)
            throws ReflectiveOperationException {
        Method m = owner.getDeclaredMethod(name, types);
        m.setAccessible(true);
        return lookup.unreflect(m);
    }
}
