package com.ryanmichalak.intercooler.minecraftapi;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.Permissions;

import java.util.function.Predicate;

/**
 * From 26.4 on the server refuses to start when a command is guarded by anything but vanilla's own permission check,
 * and that check only sees permissions, not who is asking. So there a singleplayer owner needs cheats enabled to run
 * the commands; up to 26.3 the owner is let through either way.
 */
public final class CommandPermissionCompat {

    private static final boolean VANILLA_CHECKS_ONLY = classExists("net.minecraft.commands.CommandBox");

    private CommandPermissionCompat() {}

    public static Predicate<CommandSourceStack> adapt(Predicate<CommandSourceStack> check) {
        return VANILLA_CHECKS_ONLY
                ? Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_GAMEMASTER))
                : check;
    }

    private static boolean classExists(String name) {
        try {
            Class.forName(name, false, CommandPermissionCompat.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
