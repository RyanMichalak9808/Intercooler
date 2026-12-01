package com.ryanmichalak.intercooler.command;

import com.ryanmichalak.intercooler.IntercoolerRuntime;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;

public final class IntercoolerCommand {

    private IntercoolerCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        IntercoolerCommandRegistrar.register(dispatcher, IntercoolerRuntime::hasIntercoolerCommandPermission);
    }
}