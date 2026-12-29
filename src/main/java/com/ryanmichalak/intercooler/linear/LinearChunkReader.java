package com.ryanmichalak.intercooler.linear;

import com.ryanmichalak.intercooler.IntercoolerRuntime;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reads every chunk of a region file once, for tools that walk a whole world.
 *
 * <p>Works on the file alone: it does not open the region for the game, keeps nothing in the
 * region cache, and never moves or rewrites the file, not even a damaged one. Cold files are
 * unpacked one piece at a time, so only a small part of the region is unpacked at once.
 */
public final class LinearChunkReader {

    private LinearChunkReader() {}

    @FunctionalInterface
    public interface ChunkVisitor {
        /** {@code nbt} belongs to the visitor. The local index is {@code x + z * 32}. */
        void visit(int localIndex, byte[] nbt) throws IOException;
    }

    public static void forEachChunk(Path file, ChunkVisitor visitor) throws IOException {
        LinearRegionFile.EncodedLinearFile encoded = LinearRegionFile.readVerified(file);
        if (encoded.version != IcRegionCodec.IC_VERSION) {
            byte[] body = LinearRegionFile.decompressEncodedLinearFile(file, encoded).bytes;
            visitPlainBody(file, body, visitor);
            return;
        }
        IcRegionCodec.Parsed region = IcRegionCodec.parse(encoded.compressedBody, encoded.compressedBodyLength);
        for (int i = 0; i < region.sizes.length; i++) {
            if (region.frames[i] == null) continue;
            byte[] nbt = new byte[region.sizes[i]];
            IcRegionCodec.unpackFrame(region.dict, region.frames[i], nbt, 0, nbt.length, i);
            visitor.visit(i, nbt);
        }
        for (IcRegionCodec.SegPart part : region.parts) {
            part.unpack((i, a, off, n) -> {
                if (region.inSegment.get(i)) visitor.visit(i, Arrays.copyOfRange(a, off, off + n));
            });
        }
    }

    private static void visitPlainBody(Path file, byte[] body, ChunkVisitor visitor) throws IOException {
        int at = 1024 * 8;
        if (body.length < at) throw new IOException("[Intercooler] Decompressed body too short in: " + file);
        for (int i = 0; i < 1024; i++) {
            int h = i * 8;
            int size = ((body[h] & 0xFF) << 24) | ((body[h + 1] & 0xFF) << 16) | ((body[h + 2] & 0xFF) << 8) | (body[h + 3] & 0xFF);
            if (size < 0 || size > body.length - at) throw new IOException("[Intercooler] Bad chunk size in: " + file);
            if (size > 0) visitor.visit(i, Arrays.copyOfRange(body, at, at + size));
            at += size;
        }
    }

    /**
     * Writes chunks the game has saved but Intercooler still holds in memory, for every open
     * region of {@code folder}, so that the files are up to date.
     */
    public static void flushOpenRegions(Path folder) throws IOException {
        Path wanted = folder.toAbsolutePath().normalize();
        List<LinearRegionFile> dirty = new ArrayList<>();
        for (LinearRegionFile region : LinearRegionFile.ALL_OPEN) {
            if (region.isDirty() && wanted.equals(region.getNormalizedPath().getParent())) dirty.add(region);
        }
        if (!dirty.isEmpty()) IntercoolerRuntime.flushRegionsBlocking(dirty, null);
    }
}
