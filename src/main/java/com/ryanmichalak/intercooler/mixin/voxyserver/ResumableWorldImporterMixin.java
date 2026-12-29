package com.ryanmichalak.intercooler.mixin.voxyserver;

import com.ryanmichalak.intercooler.voxyserver.IntercoolerRegions;
import com.ryanmichalak.intercooler.voxyserver.RegionLodImport;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

/** Lets {@code /voxyserver import existing} read .linear regions. Applied only by {@link VoxyServerMixinPlugin}. */
@Pseudo
@Mixin(targets = "com.dripps.voxyserver.server.ResumableWorldImporter", remap = false)
public abstract class ResumableWorldImporterMixin {

    @Shadow @Final private ServerLevel level;
    @Shadow private volatile boolean cancelled;
    @Shadow private int chunks;

    @Redirect(method = "run", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;list(Ljava/nio/file/Path;)Ljava/util/stream/Stream;"), remap = false)
    private Stream<Path> intercooler$listRegions(Path folder) throws IOException {
        return IntercoolerRegions.list(folder);
    }

    @Inject(method = "importRegion", at = @At("HEAD"), cancellable = true, remap = false)
    private void intercooler$importLinear(Path region, Map<String, ?> dependencies, @Coerce Object update,
                                          @Coerce Object storage, CallbackInfo ci) throws IOException {
        Path file = IntercoolerRegions.realFile(region);
        if (!IntercoolerRegions.isLinear(file)) return;
        RegionLodImport.run(this, this.level, file, update, storage, () -> this.cancelled, () -> ++this.chunks);
        ci.cancel();
    }
}
