package com.ryanmichalak.intercooler.loaderfamilies;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import com.ryanmichalak.intercooler.minecraftapi.MinecraftFamily;

/**
 * Minimal contract for a loader-family bootstrap.
 *
 * Targets should choose one Minecraft family and hand it to a reusable loader
 * family bootstrap.
 */
public interface LoaderBootstrap {

    default IntercoolerRuntime installRuntime(MinecraftFamily minecraftFamily) {
        return IntercoolerRuntime.install(minecraftFamily);
    }
}
