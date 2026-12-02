package com.ryanmichalak.intercooler.linear;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.LongAdder;

/**
 * Crash-safe file replacement used by every region write (hot flushes, cold
 * swaps, backups).
 *
 * <ol>
 *   <li>write the new bytes to a temporary sibling file,</li>
 *   <li>{@code FileChannel.force(true)} so the data is on disk,</li>
 *   <li>{@code Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)} over the target,</li>
 *   <li>fsync the parent directory so the rename itself survives power loss
 *       (best effort: not every OS lets a directory be opened).</li>
 * </ol>
 *
 * A crash at any point leaves either the old file or the complete new file,
 * never a zero-length or half-written region.
 *
 * <p>On Windows the rename in step 3 fails with {@link AccessDeniedException}
 * (or a sharing-violation {@link FileSystemException}) while another process
 * briefly holds the target open: Defender, the search indexer, a backup tool.
 * {@link #commit} retries that case a few times with a short backoff before
 * giving up. The temp file is already fsynced, so a retry changes nothing
 * about the crash-safety guarantees.
 */
public final class AtomicFiles {

    private AtomicFiles() {}

    /** Writes {@code data[off, off+len)} to {@code tmp}, fsyncs it, and returns the fsync time in ns. */
    public static long writeSynced(Path tmp, byte[] data, int off, int len) throws IOException {
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buf = ByteBuffer.wrap(data, off, len);
            while (buf.hasRemaining()) ch.write(buf);
            long t = System.nanoTime();
            ch.force(true);
            return System.nanoTime() - t;
        }
    }

    /** Backoff before each retry of a rename that another process blocked (ms). */
    static final long[] RETRY_BACKOFF_MS = {15L, 30L, 60L, 120L, 240L};

    private static final LongAdder COMMIT_RETRIES = new LongAdder();
    private static final LongAdder COMMITS_RECOVERED = new LongAdder();
    private static final LongAdder COMMITS_FAILED = new LongAdder();

    /** Renames that hit a lock and were retried (each retry counts once). */
    public static long commitRetries()     { return COMMIT_RETRIES.sum(); }
    /** Commits that succeeded only after one or more retries. */
    public static long commitsRecovered()  { return COMMITS_RECOVERED.sum(); }
    /** Commits that still failed after every retry. */
    public static long commitsFailed()     { return COMMITS_FAILED.sum(); }

    /** Test hook: lets a test inject a move that fails on purpose. */
    interface Mover { void move(Path tmp, Path target) throws IOException; }

    private static final Mover DEFAULT_MOVER = AtomicFiles::moveOnce;
    static volatile Mover mover = DEFAULT_MOVER;
    static volatile boolean sleepBetweenRetries = true;

    static void resetForTest() {
        mover = DEFAULT_MOVER;
        sleepBetweenRetries = true;
        COMMIT_RETRIES.reset();
        COMMITS_RECOVERED.reset();
        COMMITS_FAILED.reset();
    }

    /**
     * Atomically moves {@code tmp} over {@code target}, then fsyncs the
     * directory. A rename blocked by another process holding the target is
     * retried up to {@link #RETRY_BACKOFF_MS}{@code .length} times (about half a
     * second in total) before the original exception is thrown.
     */
    public static void commit(Path tmp, Path target) throws IOException {
        int attempt = 0;
        while (true) {
            try {
                mover.move(tmp, target);
                if (attempt > 0) {
                    COMMITS_RECOVERED.increment();
                    com.ryanmichalak.intercooler.IntercoolerRuntime.LOGGER.info(
                            "[Intercooler] Rename of {} succeeded after {} retr{} (file was briefly locked by another process).",
                            target.getFileName(), attempt, attempt == 1 ? "y" : "ies");
                }
                break;
            } catch (IOException e) {
                if (!isTransientLock(e) || attempt >= RETRY_BACKOFF_MS.length) {
                    if (attempt > 0) {
                        COMMITS_FAILED.increment();
                        e.addSuppressed(new IOException("rename still blocked after " + attempt + " retries"));
                    }
                    throw e;
                }
                long delay = RETRY_BACKOFF_MS[attempt++];
                COMMIT_RETRIES.increment();
                if (sleepBetweenRetries) {
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        e.addSuppressed(ie);
                        throw e;
                    }
                }
            }
        }
        syncDirectory(target.toAbsolutePath().getParent());
    }

    private static void moveOnce(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * True for the errors another process causes by holding a file open for a
     * moment: {@link AccessDeniedException}, and a {@link FileSystemException}
     * whose reason is a Windows sharing violation or lock. A missing temp file
     * or any other I/O error is not retried.
     */
    static boolean isTransientLock(IOException e) {
        if (e instanceof NoSuchFileException || e instanceof AtomicMoveNotSupportedException) return false;
        if (e instanceof AccessDeniedException) return true;
        if (e.getClass() == FileSystemException.class) {
            String reason = ((FileSystemException) e).getReason();
            if (reason == null) return false;
            String r = reason.toLowerCase(java.util.Locale.ROOT);
            return r.contains("being used by another process") || r.contains("locked a portion")
                    || r.contains("access is denied");
        }
        return false;
    }

    /** Write, fsync and atomically replace in one call. */
    public static void replace(Path tmp, Path target, byte[] data, int off, int len) throws IOException {
        writeSynced(tmp, data, off, len);
        commit(tmp, target);
    }

    static void syncDirectory(Path dir) {
        if (dir == null) return;
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Windows cannot open directories; NTFS journals the rename itself.
        }
    }
}
