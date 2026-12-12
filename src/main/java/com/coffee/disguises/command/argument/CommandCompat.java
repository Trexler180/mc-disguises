package com.coffee.disguises.command.argument;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;

import java.util.concurrent.CompletableFuture;

//#if MC>=26.4
import net.minecraft.commands.ServerPlayerSuggestionContext;
import net.minecraft.commands.arguments.DoubleArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.SuggestionProviders;
//#else
//$$ import com.mojang.brigadier.arguments.DoubleArgumentType;
//$$ import com.mojang.brigadier.arguments.StringArgumentType;
//#endif

/**
 * Command-tree pieces whose rules changed in Minecraft 26.4.
 *
 * Since 26.4 the game only accepts argument types and suggestion providers it can
 * serialize: brigadier's own {@code StringArgumentType}/{@code DoubleArgumentType}
 * must be wrapped in the vanilla {@code StringArgument}/{@code DoubleArgument}, and
 * a custom suggestion provider must be registered through
 * {@code SuggestionProviders.serverOnly}.  Registering a bare one throws at server
 * start.  Reading argument values back is unchanged
 * ({@code StringArgumentType.getString} etc. still work).
 *
 * 26.4 also computes server-side suggestions with a
 * {@code ServerPlayerSuggestionContext} as the source rather than a
 * {@code CommandSourceStack}, so suggestion code takes a {@code CommandContext<?>}
 * and finds the player through {@link #suggestingPlayer}.
 */
public final class CommandCompat {

    private CommandCompat() {}

    /** A suggestion provider that does not depend on the type of the command source. */
    @FunctionalInterface
    public interface Suggester {
        CompletableFuture<Suggestions> suggest(CommandContext<?> ctx, SuggestionsBuilder builder)
                throws CommandSyntaxException;
    }

    //#if MC>=26.4
    public static ArgumentType<String> word() {
        return StringArgument.word();
    }

    public static ArgumentType<String> string() {
        return StringArgument.string();
    }

    public static ArgumentType<String> greedyString() {
        return StringArgument.greedyString();
    }

    public static ArgumentType<Double> doubleArg(double min, double max) {
        return DoubleArgument.doubleArg(min, max);
    }

    public static SuggestionProvider<CommandSourceStack> suggestions(Suggester suggester) {
        return SuggestionProviders.serverOnly((server, ctx, builder) -> suggester.suggest(ctx, builder));
    }
    //#else
    //$$ public static ArgumentType<String> word() {
    //$$     return StringArgumentType.word();
    //$$ }
    //$$
    //$$ public static ArgumentType<String> string() {
    //$$     return StringArgumentType.string();
    //$$ }
    //$$
    //$$ public static ArgumentType<String> greedyString() {
    //$$     return StringArgumentType.greedyString();
    //$$ }
    //$$
    //$$ public static ArgumentType<Double> doubleArg(double min, double max) {
    //$$     return DoubleArgumentType.doubleArg(min, max);
    //$$ }
    //$$
    //$$ public static SuggestionProvider<CommandSourceStack> suggestions(Suggester suggester) {
    //$$     return suggester::suggest;
    //$$ }
    //#endif

    /** The player asking for suggestions, or null if it is not a player. */
    public static ServerPlayer suggestingPlayer(CommandContext<?> ctx) {
        Object source = ctx.getSource();
        if (source instanceof CommandSourceStack stack) return stack.getPlayer();
        //#if MC>=26.4
        if (source instanceof ServerPlayerSuggestionContext suggestion
                && suggestion.entity() instanceof ServerPlayer player) {
            return player;
        }
        //#endif
        return null;
    }
}
