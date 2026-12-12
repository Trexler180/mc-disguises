package com.coffee.disguises.util;

//#if MC>=26.4
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
//#endif
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;

import java.lang.reflect.Method;
import java.util.function.Predicate;
import java.util.function.IntSupplier;

/**
 * Runtime bridge for fabric-permissions-api.
 *
 * The upstream API is optional here because the unobfuscated 26.1 toolchain can
 * outpace precompiled API jars. If the API is present at runtime we delegate to
 * it reflectively; otherwise we fall back to vanilla op-level checks.
 */
public final class PermissionCompat {

    private static final Method CHECK_METHOD = findCheckMethod();

    private PermissionCompat() {}

    /**
     * Creates a permission predicate whose vanilla fallback level is resolved for
     * every check. This keeps registered command predicates in sync after a config
     * reload replaces {@code DisguisesMod.CONFIG}.
     *
     * Deliberately supplier-only: an {@code int} overload would capture the level at
     * command-registration time, so editing permLevel* and running /disguises reload
     * would silently have no effect. Commands are registered once per server start,
     * which makes that failure mode both easy to introduce and hard to notice.
     */
    public static Predicate<CommandSourceStack> require(
            String permission, IntSupplier fallbackLevel) {
        //#if MC>=26.4
        // Since 26.4 a command requirement must be one the game can identify
        // (vanilla's PermissionProviderCheck or Fabric's PermissionPredicates); a
        // bare lambda is rejected when the command is registered.  `false` is the
        // answer for anything that is not a command source, which never happens
        // for these server-side commands.
        return PermissionPredicates.custom(context -> {
            CommandSourceStack source = context.orElse(PermissionContext.COMMAND_SOURCE_STACK, null);
            return source != null && check(source, permission, fallbackLevel.getAsInt());
        }, false);
        //#else
        //$$ return source -> check(source, permission, fallbackLevel.getAsInt());
        //#endif
    }

    public static boolean check(CommandSourceStack source, String permission, int fallbackLevel) {
        if (CHECK_METHOD != null) {
            try {
                Object result = CHECK_METHOD.invoke(null, source, permission, fallbackLevel);
                if (result instanceof Boolean allowed) {
                    return allowed;
                }
            } catch (ReflectiveOperationException ignored) {
                // Fall back to vanilla permissions below.
            }
        }

        return source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(fallbackLevel)));
    }

    private static Method findCheckMethod() {
        try {
            Class<?> permissionsClass = Class.forName("me.lucko.fabric.api.permissions.v0.Permissions");
            return permissionsClass.getMethod("check", CommandSourceStack.class, String.class, int.class);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
