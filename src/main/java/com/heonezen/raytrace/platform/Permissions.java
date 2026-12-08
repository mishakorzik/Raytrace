package com.heonezen.raytrace.platform;

import com.heonezen.raytrace.util.Mappings;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.function.Predicate;

// Permissions: raytrace.admin (the commands; operators by default) and raytrace.bypass (no hiding; nobody by default). With the
// fabric-permissions-api installed (LuckPerms and others provide it) both are checked through it; without it raytrace.admin falls
// back to operator level 2 and raytrace.bypass is off for everyone.
public final class Permissions {

    public static final String ADMIN = "raytrace.admin";
    public static final String BYPASS = "raytrace.bypass";

    // Operator level of the commands without a permissions mod: game masters (level 2) and up.
    private static final int ADMIN_LEVEL = 2;

    private Permissions() {}

    private static final class Api {
        static final Class<?> PERMISSIONS = load();
        // check(Entity, String, boolean) and check(<command source>, String, int), found by their shape.
        static final Method ENTITY_BOOLEAN = find(false, boolean.class);
        static final Method SOURCE_LEVEL = find(true, int.class);

        private static Class<?> load() {
            try {
                return Class.forName("me.lucko.fabric.api.permissions.v0.Permissions", true, Permissions.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError exception) {
                return null;
            }
        }

        private static Method find(boolean source, Class<?> defaultType) {
            if (PERMISSIONS == null) {
                return null;
            }
            Class<?> entity = Handles.type("net.minecraft.world.entity.Entity");
            Class<?> sourceStack = Handles.type("net.minecraft.commands.CommandSourceStack");
            for (Method method : PERMISSIONS.getMethods()) {
                Class<?>[] parameters = method.getParameterTypes();
                if (!method.getName().equals("check") || parameters.length != 3 || parameters[1] != String.class || parameters[2] != defaultType || method.getReturnType() != boolean.class) {
                    continue;
                }
                if (source ? sourceStack != null && parameters[0].isAssignableFrom(sourceStack) : entity != null && parameters[0].isAssignableFrom(entity) && !parameters[0].isAssignableFrom(Object.class)) {
                    return method;
                }
            }
            return null;
        }
    }

    // The vanilla operator check: hasPermission(int) up to 1.21.10, permissions().hasPermission(Permission) since 1.21.11.
    private static final class Vanilla {
        static final Class<?> SOURCE = Handles.type("net.minecraft.commands.CommandSourceStack");
        static final MethodHandle HAS_LEVEL = Handles.virtual(SOURCE, MethodType.methodType(boolean.class, Object.class, int.class), new Class<?>[]{int.class}, "hasPermission");
        static final MethodHandle PERMISSIONS = Handles.getter(SOURCE, MethodType.methodType(Object.class, Object.class), "permissions");
        static final Object ADMIN_PERMISSION = adminPermission();
        static final MethodHandle SET_HAS = setHas();

        private static Object adminPermission() {
            try {
                Class<?> level = Mappings.forName("net.minecraft.server.permissions.PermissionLevel");
                Object gamemasters = Mappings.anyMethod(level, "byId", int.class).invoke(null, ADMIN_LEVEL);
                Class<?> hasLevel = Mappings.forName("net.minecraft.server.permissions.Permission$HasCommandLevel");
                return hasLevel.getConstructor(level).newInstance(gamemasters);
            } catch (Throwable throwable) {
                return null;
            }
        }

        private static MethodHandle setHas() {
            Class<?> set = Handles.type("net.minecraft.server.permissions.PermissionSet");
            Class<?> permission = Handles.type("net.minecraft.server.permissions.Permission");
            return Handles.virtual(set, MethodType.methodType(boolean.class, Object.class, Object.class), new Class<?>[]{permission}, "hasPermission");
        }
    }

    // The requirement on the admin commands' tree. Up to 26.3 any predicate will do, so it is hasAdmin itself. 26.4 checks every
    // node's requirement while it builds the command tree and will not start with any other kind: there it is the same check
    // wrapped by Fabric API's PermissionPredicates.custom, or, with an older Fabric API that lacks it (as for early 26.4
    // snapshots), vanilla's own check for operator level 2, which is all such a server can take.
    public static Predicate<Object> commandRequirement() {
        if (Mappings.optionalClass("net.minecraft.commands.CommandBox") == null) {
            return Permissions::hasAdmin;
        }
        Predicate<Object> requirement = fabricRequirement();
        if (requirement != null) {
            return requirement;
        }
        requirement = vanillaRequirement();
        if (requirement != null) {
            if (Api.PERMISSIONS != null) {
                Log.info("Raytrace: this Fabric API cannot carry " + ADMIN + " into the command tree, so /raytrace needs operator level " + ADMIN_LEVEL + "; a newer Fabric API lifts this.");
            }
            return requirement;
        }
        Log.warning("Raytrace found no command requirement this Minecraft accepts; the server may refuse to load its commands.");
        return Permissions::hasAdmin;
    }

    // Null when this Fabric API cannot wrap a check of our own: it has no permission API, or an older one without custom().
    @SuppressWarnings("unchecked")
    private static Predicate<Object> fabricRequirement() {
        ClassLoader loader = Permissions.class.getClassLoader();
        Method custom;
        try {
            custom = Class.forName("net.fabricmc.fabric.api.permission.v1.PermissionPredicates", true, loader).getMethod("custom", Predicate.class, boolean.class);
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError absent) {
            return null;
        }
        try {
            Class<?> context = Class.forName("net.fabricmc.fabric.api.permission.v1.PermissionContext", true, loader);
            Class<?> key = Class.forName("net.fabricmc.fabric.api.permission.v1.PermissionContext$Key", true, loader);
            Object sourceKey = context.getField("COMMAND_SOURCE_STACK").get(null);
            Method get = context.getMethod("get", key);
            Predicate<Object> check = permissionContext -> {
                try {
                    return hasAdmin(get.invoke(permissionContext, sourceKey));
                } catch (ReflectiveOperationException | RuntimeException exception) {
                    return false;
                }
            };
            // false: what anything that is not a command source gets.
            return (Predicate<Object>) custom.invoke(null, check, false);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            Log.warning("Raytrace could not use Fabric API's PermissionPredicates for /raytrace: " + exception);
            return null;
        }
    }

    // Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_GAMEMASTER)), as vanilla's level-2 commands have.
    @SuppressWarnings("unchecked")
    private static Predicate<Object> vanillaRequirement() {
        try {
            Class<?> check = Mappings.forName("net.minecraft.server.permissions.PermissionCheck");
            Class<?> permission = Mappings.forName("net.minecraft.server.permissions.Permission");
            Object gamemaster = Mappings.field(Mappings.forName("net.minecraft.server.permissions.Permissions"), "COMMANDS_GAMEMASTER").get(null);
            Object require = Mappings.forName("net.minecraft.server.permissions.PermissionCheck$Require").getConstructor(permission).newInstance(gamemaster);
            return (Predicate<Object>) Mappings.method(Mappings.forName("net.minecraft.commands.Commands"), "hasPermission", check).invoke(null, require);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            Log.warning("Raytrace could not make vanilla's operator check for /raytrace: " + exception);
            return null;
        }
    }

    // Whether a command source may use the admin commands.
    public static boolean hasAdmin(Object source) {
        if (source == null) {
            return false;
        }
        if (Api.SOURCE_LEVEL != null) {
            try {
                return (Boolean) Api.SOURCE_LEVEL.invoke(null, source, ADMIN, ADMIN_LEVEL);
            } catch (Throwable ignored) {
                // the operator check below
            }
        }
        return hasOperatorLevel(source);
    }

    private static boolean hasOperatorLevel(Object source) {
        try {
            if (Vanilla.HAS_LEVEL != null) {
                return (boolean) Vanilla.HAS_LEVEL.invokeExact(source, ADMIN_LEVEL);
            }
            if (Vanilla.PERMISSIONS != null && Vanilla.SET_HAS != null && Vanilla.ADMIN_PERMISSION != null) {
                Object set = (Object) Vanilla.PERMISSIONS.invokeExact(source);
                return set != null && (boolean) Vanilla.SET_HAS.invokeExact(set, Vanilla.ADMIN_PERMISSION);
            }
        } catch (Throwable ignored) {
            // no permission
        }
        return false;
    }

    // Whether a player bypasses all hiding. Only a permissions mod can grant it.
    public static boolean hasBypass(Object player) {
        if (player == null || Api.ENTITY_BOOLEAN == null) {
            return false;
        }
        try {
            return (Boolean) Api.ENTITY_BOOLEAN.invoke(null, player, BYPASS, false);
        } catch (Throwable throwable) {
            return false;
        }
    }

    // Which permission system is in use, for the start-up log.
    public static String describe() {
        return Api.PERMISSIONS != null ? "fabric-permissions-api" : "operator level " + ADMIN_LEVEL + " (install a permissions mod such as LuckPerms to use raytrace.admin / raytrace.bypass)";
    }

    // Why the operator check cannot be made, or null.
    public static String problem() {
        if (Vanilla.HAS_LEVEL == null && (Vanilla.PERMISSIONS == null || Vanilla.SET_HAS == null || Vanilla.ADMIN_PERMISSION == null)) {
            return "neither CommandSourceStack.hasPermission(int) nor permissions().hasPermission(Permission) was found";
        }
        return null;
    }
}
