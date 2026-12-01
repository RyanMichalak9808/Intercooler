package com.ryanmichalak.intercooler.linear;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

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

    /** Atomically moves {@code tmp} over {@code target}, then fsyncs the directory. */
    public static void commit(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        syncDirectory(target.toAbsolutePath().getParent());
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
