package com.ryanmichalak.intercooler.linear;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** The Windows rename-collision case from a Chunky pregen under memory pressure. */
class AtomicFilesRetryTest {

    @TempDir
    Path dir;

    @BeforeEach
    void setUp() {
        AtomicFiles.resetForTest();
        AtomicFiles.sleepBetweenRetries = false;
    }

    @AfterEach
    void tearDown() { AtomicFiles.resetForTest(); }

    private Path[] files() throws IOException {
        Path target = dir.resolve("r.6.3.linear");
        Path wip = dir.resolve("r.6.3.linear.wip");
        Files.writeString(target, "old");
        AtomicFiles.writeSynced(wip, "new".getBytes(StandardCharsets.UTF_8), 0, 3);
        return new Path[]{wip, target};
    }

    private static void realMove(Path a, Path b) throws IOException {
        Files.move(a, b, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    @Test
    void lockedRenameIsRetriedUntilItSucceeds() throws IOException {
        Path[] f = files();
        AtomicInteger calls = new AtomicInteger();
        AtomicFiles.mover = (tmp, target) -> {
            if (calls.incrementAndGet() <= 2) throw new AccessDeniedException(tmp + " -> " + target);
            realMove(tmp, target);
        };
        AtomicFiles.commit(f[0], f[1]);
        assertEquals(3, calls.get());
        assertEquals("new", Files.readString(f[1]));
        assertFalse(Files.exists(f[0]));
        assertEquals(2, AtomicFiles.commitRetries());
        assertEquals(1, AtomicFiles.commitsRecovered());
        assertEquals(0, AtomicFiles.commitsFailed());
    }

    @Test
    void sharingViolationIsRetriedToo() throws IOException {
        Path[] f = files();
        AtomicInteger calls = new AtomicInteger();
        AtomicFiles.mover = (tmp, target) -> {
            if (calls.incrementAndGet() == 1) {
                throw new FileSystemException(tmp.toString(), target.toString(),
                        "The process cannot access the file because it is being used by another process");
            }
            realMove(tmp, target);
        };
        AtomicFiles.commit(f[0], f[1]);
        assertEquals("new", Files.readString(f[1]));
    }

    @Test
    void persistentLockFailsAfterTheLastRetryAndLeavesTheOldFile() throws IOException {
        Path[] f = files();
        AtomicInteger calls = new AtomicInteger();
        AtomicFiles.mover = (tmp, target) -> {
            calls.incrementAndGet();
            throw new AccessDeniedException(tmp + " -> " + target);
        };
        AccessDeniedException e = assertThrows(AccessDeniedException.class, () -> AtomicFiles.commit(f[0], f[1]));
        assertEquals(AtomicFiles.RETRY_BACKOFF_MS.length + 1, calls.get());
        assertEquals(1, e.getSuppressed().length);
        assertEquals("old", Files.readString(f[1]), "target must be untouched");
        assertEquals("new", Files.readString(f[0]), "synced temp file stays for the next flush");
        assertEquals(1, AtomicFiles.commitsFailed());
    }

    @Test
    void otherErrorsAreNotRetried() throws IOException {
        Path[] f = files();
        AtomicInteger calls = new AtomicInteger();
        AtomicFiles.mover = (tmp, target) -> {
            calls.incrementAndGet();
            throw new NoSuchFileException(tmp.toString());
        };
        assertThrows(NoSuchFileException.class, () -> AtomicFiles.commit(f[0], f[1]));
        assertEquals(1, calls.get());
        assertEquals(0, AtomicFiles.commitRetries());
    }

    @Test
    void backoffTotalStaysUnderHalfASecond() {
        long total = 0;
        for (long d : AtomicFiles.RETRY_BACKOFF_MS) total += d;
        assertTrue(total <= 500, "total backoff " + total + "ms");
    }
}
