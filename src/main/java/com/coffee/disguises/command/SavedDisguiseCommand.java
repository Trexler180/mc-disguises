package com.coffee.disguises.command;

import com.coffee.disguises.DisguisesMod;
import com.coffee.disguises.command.argument.CommandCompat;
import com.coffee.disguises.command.argument.DisguiseTypeArgument;
import com.coffee.disguises.core.DisguiseManager;
import com.coffee.disguises.core.SavedDisguisesManager;
import com.coffee.disguises.disguise.Disguise;
import com.coffee.disguises.disguise.DisguiseType;
import com.coffee.disguises.util.PermissionCompat;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * /savedisguise - manage named disguise presets.
 *
 * Usage:
 *   /savedisguise save <name> <type> [flags...]   — save a preset
 *   /savedisguise apply <name>                    — apply a saved preset
 *   /savedisguise list                            — list your presets
 *   /savedisguise delete <name>                   — delete a preset
 */
public class SavedDisguiseCommand {

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal("savedisguise")
                        .requires(PermissionCompat.require("disguises.savedisguise",
                                () -> DisguisesMod.CONFIG.permLevelSelf))

                        // /savedisguise list
                        .then(Commands.literal("list")
                                .executes(ctx -> listPresets(ctx.getSource()))
                        )

                        // /savedisguise save <name> <type+flags>
                        // Name suggestions show existing presets (overwrite);
                        // the disguise string suggests type IDs, then flags.
                        .then(Commands.literal("save")
                                .then(Commands.argument("name", CommandCompat.word())
                                        .suggests(CommandCompat.suggestions(SavedDisguiseCommand::suggestPresetNames))
                                        .then(Commands.argument("disguiseString",
                                                        CommandCompat.greedyString())
                                                .suggests(CommandCompat.suggestions(DisguiseTypeArgument::suggestTypeThenFlags))
                                                .executes(ctx -> {
                                                    String name = StringArgumentType.getString(ctx, "name");
                                                    String dstr = StringArgumentType.getString(ctx, "disguiseString");
                                                    return savePreset(ctx.getSource(), name, dstr);
                                                })
                                        )
                                )
                        )

                        // /savedisguise apply <name>
                        .then(Commands.literal("apply")
                                .then(Commands.argument("name", CommandCompat.word())
                                        .suggests(CommandCompat.suggestions(SavedDisguiseCommand::suggestPresetNames))
                                        .executes(ctx -> {
                                            String name = StringArgumentType.getString(ctx, "name");
                                            return applyPreset(ctx.getSource(), name);
                                        })
                                )
                        )

                        // /savedisguise delete <name>
                        .then(Commands.literal("delete")
                                .then(Commands.argument("name", CommandCompat.word())
                                        .suggests(CommandCompat.suggestions(SavedDisguiseCommand::suggestPresetNames))
                                        .executes(ctx -> {
                                            String name = StringArgumentType.getString(ctx, "name");
                                            return deletePreset(ctx.getSource(), name);
                                        })
                                )
                        )
        );
    }

    /** Suggests the command source's own saved preset names. */
    private static CompletableFuture<Suggestions> suggestPresetNames(
            CommandContext<?> ctx, SuggestionsBuilder builder) {
        ServerPlayer player = CommandCompat.suggestingPlayer(ctx);
        if (player == null) return builder.buildFuture();
        List<String> presets = SavedDisguisesManager.INSTANCE.list(player.getUUID());
        String partial = builder.getRemaining().toLowerCase();
        for (String p : presets) {
            if (p.startsWith(partial)) builder.suggest(p);
        }
        return builder.buildFuture();
    }

    private static int listPresets(CommandSourceStack source)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        List<String> presets = SavedDisguisesManager.INSTANCE.list(player.getUUID());
        if (presets.isEmpty()) {
            source.sendSuccess(() -> Component.literal("§7You have no saved disguise presets."), false);
            return 0;
        }
        StringBuilder sb = new StringBuilder("§6Saved presets (").append(presets.size()).append("):\n");
        for (String name : presets) {
            String value = SavedDisguisesManager.INSTANCE.get(player.getUUID(), name);
            sb.append("§7- §e").append(name).append(" §7→ §a").append(value).append("\n");
        }
        final String msg = sb.toString().trim();
        source.sendSuccess(() -> Component.literal(msg), false);
        return presets.size();
    }

    private static int savePreset(CommandSourceStack source, String name, String disguiseString)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();

        // Validate up front: apply runs the preset as "/disguise <preset>", so the
        // first token must be a disguise type or the player-skin form.  Rejecting
        // here beats a confusing failure later at apply time.
        String first = disguiseString.trim().split("\\s+")[0].toLowerCase();
        boolean valid = first.equals("player") || first.equals("as")
                || DisguiseType.fromId(first).isPresent();
        if (!valid) {
            source.sendFailure(Component.literal(
                    "§cUnknown disguise type §e" + first
                            + "§c. Use §e/savedisguise save " + name
                            + " <type> [flags...]§c (or §eplayer <name>§c)."));
            return 0;
        }

        int max = DisguisesMod.CONFIG.maxSavedPresetsPerPlayer;
        if (!SavedDisguisesManager.INSTANCE.save(player.getUUID(), name, disguiseString, max)) {
            source.sendFailure(Component.literal(
                    "§cYou already have the maximum of §e" + max
                            + " §csaved presets. Delete one with §e/savedisguise delete <name>§c."));
            return 0;
        }
        source.sendSuccess(() -> Component.literal(
                "§aSaved disguise preset §e" + name + " §7→ §a" + disguiseString), false);
        return 1;
    }

    private static int applyPreset(CommandSourceStack source, String name)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        String disguiseString = SavedDisguisesManager.INSTANCE.get(player.getUUID(), name);
        if (disguiseString == null) {
            source.sendFailure(Component.literal(
                    "§cNo preset named §e" + name + "§c. Use §e/savedisguise list§c to see your presets."));
            return 0;
        }
        // Delegate to the /disguise command to avoid duplicating the disguise logic.
        //
        // performPrefixedCommand returns void, so success is detected by checking
        // whether the active disguise actually changed.  applyDisguise always stores
        // a fresh Disguise instance (the async skin fetch on player disguises relies
        // on that same identity invariant), so an unchanged reference means /disguise
        // rejected the preset — the type is now in disabledEntityTypes, the player
        // lost the permission, the flags no longer parse — and has already said why.
        // Reporting success here regardless is how a red error and a green
        // "Applied preset" ended up printed back to back.
        Disguise before = DisguiseManager.INSTANCE.getDisguise(player);
        source.getServer().getCommands().performPrefixedCommand(source, "disguise " + disguiseString);
        Disguise after = DisguiseManager.INSTANCE.getDisguise(player);

        if (after == null || after == before) return 0;

        source.sendSuccess(() -> Component.literal("§aApplied preset §e" + name), false);
        return 1;
    }

    private static int deletePreset(CommandSourceStack source, String name)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        boolean removed = SavedDisguisesManager.INSTANCE.delete(player.getUUID(), name);
        if (!removed) {
            source.sendFailure(Component.literal("§cNo preset named §e" + name + "§c."));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("§aDeleted preset §e" + name), false);
        return 1;
    }
}
