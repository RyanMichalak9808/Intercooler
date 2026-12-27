package com.ryanmichalak.intercooler.minecraftapi;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.minecraft.commands.arguments.DimensionArgument;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;

/**
 * Command arguments that work from 26.1 on. 26.4 only accepts Minecraft's own argument types (IntegerArgument,
 * StringArgument) in server commands, which older versions don't have, and changed the return type of
 * {@code DimensionArgument.dimension()}, which a compiled call would name. So these are looked up by name.
 * Reading a value back (IntegerArgumentType.getInteger and so on) is the same in every version.
 */
public final class ArgumentCompat {

    private static final Class<?> INTEGER = find("net.minecraft.commands.arguments.IntegerArgument");
    private static final Class<?> STRING = find("net.minecraft.commands.arguments.StringArgument");
    private static final Class<?> SUGGESTION = find("net.minecraft.commands.suggestions.ServerOnlyCustomSuggestion");

    private ArgumentCompat() {}

    public static ArgumentType<Integer> integer() {
        return integer(Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    public static ArgumentType<Integer> integer(int min, int max) {
        return INTEGER == null
                ? IntegerArgumentType.integer(min, max)
                : create(INTEGER, "integer", new Class<?>[] {int.class, int.class}, min, max);
    }

    public static ArgumentType<String> greedyString() {
        return STRING == null ? StringArgumentType.greedyString() : create(STRING, "greedyString", new Class<?>[0]);
    }

    public static ArgumentType<?> dimension() {
        return create(DimensionArgument.class, "dimension", new Class<?>[0]);
    }

    /**
     * Tab completion worked out on the server. 26.4 wants a ServerOnlyCustomSuggestion, turned into a provider with
     * toBrigadier(). The provider must not use the source of the context it gets: 26.4 passes a different type.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <S> SuggestionProvider<S> suggestions(SuggestionProvider<S> provider) {
        if (SUGGESTION == null) return provider;
        Object suggestion = Proxy.newProxyInstance(ArgumentCompat.class.getClassLoader(), new Class<?>[] {SUGGESTION},
                (proxy, method, args) -> {
                    if (Modifier.isAbstract(method.getModifiers()) && method.getName().equals("generate")) {
                        // generate(server, context, builder)
                        return provider.getSuggestions((CommandContext) args[1], (SuggestionsBuilder) args[2]);
                    }
                    if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
                    return switch (method.getName()) {
                        case "equals" -> proxy == args[0];
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "toString" -> "Intercooler suggestions";
                        default -> throw new UnsupportedOperationException(method.toString());
                    };
                });
        try {
            return (SuggestionProvider<S>) SUGGESTION.getMethod("toBrigadier").invoke(suggestion);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(SUGGESTION.getName() + ".toBrigadier is missing in this Minecraft version", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> ArgumentType<T> create(Class<?> type, String factory, Class<?>[] parameters, Object... values) {
        try {
            return (ArgumentType<T>) type.getMethod(factory, parameters).invoke(null, values);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(type.getName() + "." + factory + " is missing in this Minecraft version", e);
        }
    }

    private static Class<?> find(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException e) {
            return null;
        }
    }
}
