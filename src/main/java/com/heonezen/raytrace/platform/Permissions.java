package com.heonezen.raytrace.platform;

import com.heonezen.raytrace.protocol.NativeProtocol;
import com.heonezen.raytrace.util.Mappings;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.function.Predicate;

// Permissions: raytrace.admin (the commands; operators by default) and raytrace.bypass (no hiding; nobody by default). Both are
// NeoForge permission nodes, which a permissions mod (LuckPerms, FTB Ranks and others) can grant; without one the nodes answer
// "no" and raytrace.admin falls back to operator level 2, so a plain server behaves as before.
//
// The nodes have to be handed to the API while it is being built: NeoForge fires PermissionGatherEvent.Nodes on the game bus
// during server start, and a node that was never added makes PermissionAPI.getPermission throw. So the mod registers a listener
// for that event and adds both nodes there, once per server start.
public final class Permissions {

    public static final String ADMIN = "raytrace.admin";
    public static final String BYPASS = "raytrace.bypass";

    // Operator level of the commands without a permissions mod: game masters (level 2) and up.
    private static final int ADMIN_LEVEL = 2;

    private static volatile Object adminNode;
    private static volatile Object bypassNode;
    private static volatile String nodeProblem = "the permission nodes were not registered";

    private Permissions() {}

    // The loader's permission API: PermissionAPI.getPermission(ServerPlayer, PermissionNode<Boolean>, PermissionDynamicContext[]).
    private static final class Api {
        static final String ROOT = root();
        static final Class<?> API = ROOT == null ? null : load(ROOT + ".PermissionAPI");
        static final Method GET = get();
        static final Object NO_CONTEXT = contexts();

        private static String root() {
            for (String candidate : new String[]{"net.neoforged.neoforge.server.permission"}) {
                if (load(candidate + ".PermissionAPI") != null) {
                    return candidate;
                }
            }
            return null;
        }

        private static Class<?> load(String name) {
            try {
                return Class.forName(name, true, Permissions.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError exception) {
                return null;
            }
        }

        private static Method get() {
            if (API == null) {
                return null;
            }
            Class<?> player = Handles.type("net.minecraft.server.level.ServerPlayer");
            for (Method method : API.getMethods()) {
                Class<?>[] parameters = method.getParameterTypes();
                if (method.getName().equals("getPermission") && parameters.length == 3 && player != null && parameters[0].isAssignableFrom(player) && parameters[2].isArray()) {
                    return method;
                }
            }
            return null;
        }

        private static Object contexts() {
            Class<?> key = ROOT == null ? null : load(ROOT + ".nodes.PermissionDynamicContextKey");
            return key == null ? null : Array.newInstance(key, 0);
        }

        // A boolean node whose default answer is "no": what a server without a permissions mod gets, and the operator check
        // below then decides for the commands.
        static Object node(String name) {
            try {
                Class<?> nodeClass = load(ROOT + ".nodes.PermissionNode");
                Class<?> typeClass = load(ROOT + ".nodes.PermissionType");
                Class<?> typesClass = load(ROOT + ".nodes.PermissionTypes");
                Class<?> resolverClass = load(ROOT + ".nodes.PermissionNode$PermissionResolver");
                Class<?> keyClass = load(ROOT + ".nodes.PermissionDynamicContextKey");
                if (nodeClass == null || typeClass == null || typesClass == null || resolverClass == null || keyClass == null) {
                    return null;
                }
                Object booleanType = typesClass.getField("BOOLEAN").get(null);
                Object resolver = Proxy.newProxyInstance(Permissions.class.getClassLoader(), new Class<?>[]{resolverClass}, deny());
                Constructor<?> constructor = nodeClass.getConstructor(String.class, String.class, typeClass, resolverClass, Array.newInstance(keyClass, 0).getClass());
                return constructor.newInstance("raytrace", name, booleanType, resolver, Array.newInstance(keyClass, 0));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
                return null;
            }
        }

        private static InvocationHandler deny() {
            return (proxy, method, arguments) -> switch (method.getName()) {
                case "equals" -> proxy == arguments[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> "Raytrace permission resolver";
                default -> Boolean.FALSE;
            };
        }

        // True or false when the API answered, null when it could not be asked (no API, no node, no handler yet).
        static Boolean check(Object player, Object node) {
            if (GET == null || node == null || NO_CONTEXT == null || player == null) {
                return null;
            }
            try {
                return Boolean.TRUE.equals(GET.invoke(null, player, node, NO_CONTEXT));
            } catch (ReflectiveOperationException | RuntimeException exception) {
                return null;
            }
        }
    }

    // Adds both nodes to the API while it is being built (PermissionGatherEvent.Nodes, on the game bus). Returns why not, or null.
    public static String registerNodes(Object event) {
        Object admin = Api.node("admin");
        Object bypass = Api.node("bypass");
        if (admin == null || bypass == null) {
            nodeProblem = "the permission nodes could not be made on this loader";
            return nodeProblem;
        }
        try {
            Class<?> nodeClass = admin.getClass();
            Object nodes = Array.newInstance(nodeClass, 2);
            Array.set(nodes, 0, admin);
            Array.set(nodes, 1, bypass);
            Method add = event.getClass().getMethod("addNodes", nodes.getClass());
            add.invoke(event, nodes);
            adminNode = admin;
            bypassNode = bypass;
            nodeProblem = null;
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            nodeProblem = "the permission nodes could not be registered: " + exception;
            return nodeProblem;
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
    // node's requirement while it builds the command tree and will not start with any other kind: there it is vanilla's own check
    // for operator level 2, which is all such a server can take.
    public static Predicate<Object> commandRequirement() {
        if (Mappings.optionalClass("net.minecraft.commands.CommandBox") == null) {
            return Permissions::hasAdmin;
        }
        Predicate<Object> requirement = vanillaRequirement();
        if (requirement != null) {
            if (Api.GET != null) {
                Log.info("Raytrace: this Minecraft checks command requirements itself, so /raytrace needs operator level " + ADMIN_LEVEL + " there; " + ADMIN + " still applies everywhere else.");
            }
            return requirement;
        }
        Log.warning("Raytrace found no command requirement this Minecraft accepts; the server may refuse to load its commands.");
        return Permissions::hasAdmin;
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
        // getPlayer() since 1.19; on 1.18.2 the source's entity, when it is a player.
        Object player = NativeProtocol.invokeIfPresent(source, "getPlayer");
        if (player == null) {
            Object entity = NativeProtocol.invokeIfPresent(source, "getEntity");
            player = Game.isServerPlayer(entity) ? entity : null;
        }
        if (player != null && Boolean.TRUE.equals(Api.check(player, adminNode))) {
            return true;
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
        return Boolean.TRUE.equals(Api.check(player, bypassNode));
    }

    // Which permission system is in use, for the start-up log.
    public static String describe() {
        if (Api.GET == null) {
            return "operator level " + ADMIN_LEVEL;
        }
        if (nodeProblem != null) {
            return "operator level " + ADMIN_LEVEL + " (" + nodeProblem + ")";
        }
        return ADMIN + " / " + BYPASS + " through the permission API, operator level " + ADMIN_LEVEL + " otherwise";
    }

    // Why the operator check cannot be made, or null.
    public static String problem() {
        if (Vanilla.HAS_LEVEL == null && (Vanilla.PERMISSIONS == null || Vanilla.SET_HAS == null || Vanilla.ADMIN_PERMISSION == null)) {
            return "neither CommandSourceStack.hasPermission(int) nor permissions().hasPermission(Permission) was found";
        }
        return null;
    }
}
