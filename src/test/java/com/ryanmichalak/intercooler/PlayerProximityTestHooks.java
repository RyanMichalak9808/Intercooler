package com.ryanmichalak.intercooler;

import java.util.BitSet;

/** Exposes package-private PlayerProximity helpers to tests in other packages. */
public final class PlayerProximityTestHooks {
    private PlayerProximityTestHooks() {}

    public static BitSet mask(long[] playerChunks, int regionX, int regionZ, int radius) {
        return PlayerProximity.keepHotMask(playerChunks, regionX, regionZ, radius);
    }
}
