package com.heonezen.raytrace.command;

import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.config.WorldSettings;
import com.heonezen.raytrace.engine.RaytraceEngine;
import com.heonezen.raytrace.platform.Game;
import com.heonezen.raytrace.platform.Log;
import com.heonezen.raytrace.platform.Messages;
import com.heonezen.raytrace.platform.Permissions;
import com.heonezen.raytrace.util.Mappings;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.function.Supplier;

// /raytrace (alias /rt): reload and why. Brigadier trees are built over the command source as a plain Object, so they fit every
// game version; the source's own type never appears here.
public final class RaytraceCommand {

    // What the commands work on: null while the mod is not running.
    public record Target(RaytraceConfig config, RaytraceEngine engine) {}

    // Minecraft 26.4 builds its command tree only from its own argument types: a plain Brigadier one stops the server from
    // loading its data packs. Those wrap Brigadier's, whose getters still read the values. Older versions take Brigadier's.
    private static final ArgumentType<Integer> INTEGER = gameArgument("net.minecraft.commands.arguments.IntegerArgument", "integer", IntegerArgumentType.integer());
    private static final ArgumentType<String> WORD = gameArgument("net.minecraft.commands.arguments.StringArgument", "word", StringArgumentType.word());
    private static final SuggestionProvider<Object> PLAYER_NAMES = playerNames();
    // Who may use the commands (raytrace.admin, else operator level 2), in a form this version's command tree takes.
    private static final Predicate<Object> ADMIN = Permissions.commandRequirement();

    private final Supplier<Target> target;

    private RaytraceCommand(Supplier<Target> target) {
        this.target = target;
    }

    public static void register(CommandDispatcher<Object> dispatcher, Supplier<Target> target) {
        RaytraceCommand command = new RaytraceCommand(target);
        dispatcher.register(command.tree("raytrace"));
        dispatcher.register(command.tree("rt"));
    }

    private LiteralArgumentBuilder<Object> tree(String name) {
        return LiteralArgumentBuilder.literal(name)
                .requires(ADMIN)
                .executes(this::usage)
                .then(LiteralArgumentBuilder.literal("reload").executes(this::reload))
                .then(LiteralArgumentBuilder.literal("why")
                        .executes(this::usage)
                        .then(RequiredArgumentBuilder.argument("player", WORD)
                                .suggests(PLAYER_NAMES)
                                .executes(this::usage)
                                .then(RequiredArgumentBuilder.argument("x", INTEGER)
                                        .executes(this::usage)
                                        .then(RequiredArgumentBuilder.argument("y", INTEGER)
                                                .executes(this::usage)
                                                .then(RequiredArgumentBuilder.argument("z", INTEGER)
                                                        .executes(this::why))))));
    }

    private static CompletableFuture<Suggestions> suggestPlayers(SuggestionsBuilder builder) {
        String partial = builder.getRemaining().toLowerCase(Locale.ROOT);
        for (Object player : Game.players()) {
            String playerName = Game.name(player);
            if (playerName.toLowerCase(Locale.ROOT).startsWith(partial)) {
                builder.suggest(playerName);
            }
        }
        return builder.buildFuture();
    }

    // The player-name suggestions. 26.4 takes only its own suggestion kinds as well, so there they are a ServerOnlyCustomSuggestion
    // (the client asks the server, which answers here) made as a proxy; older versions take the plain provider.
    @SuppressWarnings("unchecked")
    private static SuggestionProvider<Object> playerNames() {
        SuggestionProvider<Object> brigadier = (context, builder) -> suggestPlayers(builder);
        Class<?> serverOnly = Mappings.optionalClass("net.minecraft.commands.suggestions.ServerOnlyCustomSuggestion");
        if (serverOnly == null) {
            return brigadier;
        }
        try {
            Object suggestion = Proxy.newProxyInstance(serverOnly.getClassLoader(), new Class<?>[]{serverOnly}, (proxy, method, arguments) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "equals" -> proxy == arguments[0];
                        case "hashCode" -> System.identityHashCode(proxy);
                        default -> "Raytrace player names";
                    };
                }
                if (method.getName().equals("generate")) {
                    // generate(server, context, builder), and the two-argument form that leads to it: the builder comes last.
                    return suggestPlayers((SuggestionsBuilder) arguments[arguments.length - 1]);
                }
                // serializable() and toBrigadier(): the interface's own defaults.
                Method own = serverOnly.getMethod(method.getName(), method.getParameterTypes());
                if (!own.isDefault()) {
                    throw new UnsupportedOperationException(method.toString());
                }
                return InvocationHandler.invokeDefault(proxy, own, arguments);
            });
            return (SuggestionProvider<Object>) Mappings.method(serverOnly, "toBrigadier").invoke(suggestion);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            Log.warning("Raytrace could not make player-name suggestions of " + serverOnly.getName() + " for /raytrace: " + exception);
            return brigadier;
        }
    }

    // The game's own argument type from its static factory where this version has one, else the Brigadier one.
    @SuppressWarnings("unchecked")
    private static <T> ArgumentType<T> gameArgument(String owner, String factory, ArgumentType<T> brigadier) {
        Class<?> type = Mappings.optionalClass(owner);
        if (type == null) {
            return brigadier;
        }
        try {
            return (ArgumentType<T>) Mappings.method(type, factory).invoke(null);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            Log.warning("Raytrace could not use " + owner + "." + factory + "() for /raytrace; using Brigadier's own type: " + exception);
            return brigadier;
        }
    }

    private int usage(CommandContext<Object> context) {
        Object source = context.getSource();
        Messages.send(source, "/raytrace reload", Messages.Colour.GRAY);
        Messages.send(source, "/raytrace why <player> <x> <y> <z> - why that block is real or fake for the player", Messages.Colour.GRAY);
        return 1;
    }

    private int reload(CommandContext<Object> context) {
        Object source = context.getSource();
        Target current = target.get();
        if (current == null) {
            Messages.send(source, "Raytrace is not running.", Messages.Colour.RED);
            return 0;
        }
        Map<String, WorldSettings> before = current.config().worldsSnapshot();
        if (!current.config().reload()) {
            Messages.send(source, "Raytrace could not read config.yml; the previous settings stay active. See the console.", Messages.Colour.RED);
            return 0;
        }
        current.engine().clearConfigCaches();
        current.engine().reloadAllPlayers(before);
        Messages.send(source, "Raytrace configuration reloaded.", Messages.Colour.GREEN);
        return 1;
    }

    private int why(CommandContext<Object> context) {
        Object source = context.getSource();
        Target current = target.get();
        if (current == null) {
            Messages.send(source, "Raytrace is not running.", Messages.Colour.RED);
            return 0;
        }
        Object player = Game.playerByName(StringArgumentType.getString(context, "player"));
        if (player == null) {
            Messages.send(source, "No such player online.", Messages.Colour.RED);
            return 0;
        }
        int x = IntegerArgumentType.getInteger(context, "x");
        int y = IntegerArgumentType.getInteger(context, "y");
        int z = IntegerArgumentType.getInteger(context, "z");
        current.engine().explainCell(player, x, y, z, text -> Messages.send(source, text, Messages.Colour.GRAY));
        return 1;
    }
}
