package com.ryanmichalak.intercooler.mixin.voxyserver;

import com.ryanmichalak.intercooler.voxyserver.IntercoolerRegions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** VoxyServer skips regions whose size and date did not change; for Intercooler worlds that is the .linear file. */
@Pseudo
@Mixin(targets = "com.dripps.voxyserver.server.RegionImportCheckpoint$Fingerprint", remap = false)
public abstract class RegionFingerprintMixin {

    @ModifyVariable(method = "read", at = @At("HEAD"), argsOnly = true, remap = false)
    private static Path intercooler$realFile(Path path) {
        return IntercoolerRegions.realFile(path);
    }

    @Redirect(method = "read", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/attribute/BasicFileAttributes;size()J"), remap = false)
    private static long intercooler$size(BasicFileAttributes attributes, Path path) {
        long size = attributes.size();
        return size > 0L && IntercoolerRegions.isLinear(path) ? size + IntercoolerRegions.SIZE_OFFSET : size;
    }
}
