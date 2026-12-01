package com.ryanmichalak.intercooler;

import com.ryanmichalak.intercooler.mc263.Minecraft263Family;
import com.ryanmichalak.intercooler.targets.Fabric263Target;
import com.ryanmichalak.intercooler.voxy.VoxyCompatClientCommands;
import com.ryanmichalak.intercooler.voxy.VoxyCompatServerCommands;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;

public class Intercooler implements ModInitializer, ClientModInitializer {

    public static void installForTests() {
        IntercoolerRuntime.install(Minecraft263Family.INSTANCE);
    }

    @Override
    public void onInitialize() {
        Fabric263Target.INSTANCE.onInitialize();

        if (FabricLoader.getInstance().isModLoaded("voxy")) {
            net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback.EVENT.register(
                    (dispatcher, registryAccess, environment) ->
                            VoxyCompatServerCommands.register(dispatcher));
        }

        if (FabricLoader.getInstance().isModLoaded("c2me-opts-accel-opencl")) {
            IntercoolerRuntime.LOGGER.warn(
                    "[Intercooler] c2me-opts-accel-opencl is loaded. This C2ME OpenCL module has been reported "
                            + "to stall large Intercooler worlds during spawn preparation; disable it if world "
                            + "loading hangs.");
        }
    }

    @Override
    public void onInitializeClient() {
        VoxyCompatClientCommands.register();
    }
}
