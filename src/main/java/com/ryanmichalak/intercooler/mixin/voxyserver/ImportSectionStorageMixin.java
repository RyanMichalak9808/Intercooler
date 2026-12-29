package com.ryanmichalak.intercooler.mixin.voxyserver;

import com.ryanmichalak.intercooler.voxyserver.RegionLodImport;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;

/**
 * VoxyServer writes its collected sections after every 64, which in a tall world is before one
 * chunk is done, so each section is compressed and written many times. Threads of the .linear
 * import collect more. Other threads are not affected.
 */
@Pseudo
@Mixin(targets = "com.dripps.voxyserver.server.ImportSectionStorage", remap = false)
public abstract class ImportSectionStorageMixin {

    @Shadow @Final private ThreadLocal<Map<Long, ?>> importing;

    @Inject(method = "saveImport", at = @At("HEAD"), cancellable = true, remap = false)
    private void intercooler$collectMore(boolean force, CallbackInfo ci) {
        if (force) return;
        Map<Long, ?> sections = this.importing.get();
        if (sections != null && RegionLodImport.collectMore(sections.size())) ci.cancel();
    }
}
