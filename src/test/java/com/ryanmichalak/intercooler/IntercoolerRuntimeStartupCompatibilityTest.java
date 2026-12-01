package com.ryanmichalak.intercooler;

import com.ryanmichalak.intercooler.linear.LinearCoreTestHooks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IntercoolerRuntimeStartupCompatibilityTest {

    @AfterEach
    void tearDown() {
        LinearCoreTestHooks.clearZstdStartupFailure();
    }

    @Test
    void installFailsFastWhenZstdIsUnavailable() {
        UnsatisfiedLinkError cause = new UnsatisfiedLinkError(
                "/data/data/com.tungsten.fcl/cache/fclauncher/libzstd-jni.so: dlopen failed"
        );
        LinearCoreTestHooks.setZstdStartupFailure(cause);

        IllegalStateException error = assertThrows(IllegalStateException.class, Intercooler::installForTests);

        assertTrue(error.getMessage().contains("cannot safely load worlds"));
        assertTrue(error.getMessage().contains("Android/FCL"));
        assertSame(cause, error.getCause());
    }
}
