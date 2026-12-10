package com.heonezen.raytrace.platform;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

// The running server, its players, levels and entities, reached by name on every supported version. Everything here is plain
// reads of game objects; nothing is cached across calls except the handles themselves.
public final class Game {

    private static final MethodType OBJ_TO_OBJ = MethodType.methodType(Object.class, Object.class);
    private static final MethodType OBJ_TO_INT = MethodType.methodType(int.class, Object.class);
    private static final MethodType OBJ_TO_DOUBLE = MethodType.methodType(double.class, Object.class);
    private static final MethodType OBJ_TO_FLOAT = MethodType.methodType(float.class, Object.class);
    private static final MethodType OBJ_TO_BOOL = MethodType.methodType(boolean.class, Object.class);

    private static volatile Object server;

    private Game() {}

    // The running MinecraftServer, or null before it started / after it stopped.
    public static Object server() {
        return server;
    }

    public static void setServer(Object value) {
        server = value;
    }

    // ---- the server ----

    private static final class Servers {
        static final Class<?> SERVER = Handles.type("net.minecraft.server.MinecraftServer");
        static final Class<?> PLAYER_LIST = Handles.type("net.minecraft.server.players.PlayerList");
        static final MethodHandle PLAYER_LIST_OF = Handles.getter(SERVER, OBJ_TO_OBJ, "getPlayerList");
        static final MethodHandle LEVELS = Handles.getter(SERVER, OBJ_TO_OBJ, "getAllLevels");
        static final MethodHandle OVERWORLD = Handles.getter(SERVER, OBJ_TO_OBJ, "overworld");
        static final MethodHandle SAME_THREAD = Handles.getter(SERVER, OBJ_TO_BOOL, "isSameThread");
        static final MethodHandle RUNNING = Handles.getter(SERVER, OBJ_TO_BOOL, "isRunning");
        static final MethodHandle REGISTRY_ACCESS = Handles.getter(SERVER, OBJ_TO_OBJ, "registryAccess");
        static final MethodHandle EXECUTE = Handles.virtual(SERVER, MethodType.methodType(void.class, Object.class, Runnable.class), new Class<?>[]{Runnable.class}, "execute");
        static final MethodHandle PLAYERS = Handles.getter(PLAYER_LIST, OBJ_TO_OBJ, "getPlayers");
        static final MethodHandle VIEW_DISTANCE = Handles.getter(PLAYER_LIST, OBJ_TO_INT, "getViewDistance");
        static final MethodHandle BY_NAME = Handles.virtual(PLAYER_LIST, MethodType.methodType(Object.class, Object.class, String.class), new Class<?>[]{String.class}, "getPlayerByName");
        static final MethodHandle BY_UUID = Handles.virtual(PLAYER_LIST, MethodType.methodType(Object.class, Object.class, UUID.class), new Class<?>[]{UUID.class}, "getPlayer");
    }

    // Why the server itself cannot be reached, or null.
    public static String serverProblem() {
        if (Servers.SERVER == null) {
            return "the MinecraftServer class was not found";
        }
        if (Servers.PLAYER_LIST_OF == null || Servers.PLAYERS == null || Servers.LEVELS == null || Servers.SAME_THREAD == null || Servers.EXECUTE == null) {
            return "MinecraftServer.getPlayerList / getAllLevels / isSameThread / execute or PlayerList.getPlayers was not found";
        }
        return null;
    }

    // The online players (a copy: safe to keep while players come and go).
    public static List<Object> players() {
        Object current = server;
        if (current == null || Servers.PLAYER_LIST_OF == null || Servers.PLAYERS == null) {
            return Collections.emptyList();
        }
        try {
            Object list = (Object) Servers.PLAYERS.invokeExact((Object) Servers.PLAYER_LIST_OF.invokeExact(current));
            return list instanceof List<?> players ? new ArrayList<>(players) : Collections.emptyList();
        } catch (Throwable throwable) {
            return Collections.emptyList();
        }
    }

    public static Object playerByName(String name) {
        Object current = server;
        if (current == null || Servers.BY_NAME == null) {
            return null;
        }
        try {
            return (Object) Servers.BY_NAME.invokeExact((Object) Servers.PLAYER_LIST_OF.invokeExact(current), name);
        } catch (Throwable throwable) {
            return null;
        }
    }

    public static Object playerByUuid(UUID uuid) {
        Object current = server;
        if (current == null || Servers.BY_UUID == null || uuid == null) {
            return null;
        }
        try {
            return (Object) Servers.BY_UUID.invokeExact((Object) Servers.PLAYER_LIST_OF.invokeExact(current), uuid);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Every loaded level.
    public static List<Object> levels() {
        Object current = server;
        if (current == null || Servers.LEVELS == null) {
            return Collections.emptyList();
        }
        try {
            Object levels = (Object) Servers.LEVELS.invokeExact(current);
            List<Object> result = new ArrayList<>();
            if (levels instanceof Iterable<?> iterable) {
                for (Object level : iterable) {
                    result.add(level);
                }
            }
            return result;
        } catch (Throwable throwable) {
            return Collections.emptyList();
        }
    }

    public static Object overworld() {
        Object current = server;
        if (current == null || Servers.OVERWORLD == null) {
            return null;
        }
        try {
            return (Object) Servers.OVERWORLD.invokeExact(current);
        } catch (Throwable throwable) {
            return null;
        }
    }

    public static Object registryAccess() {
        Object current = server;
        if (current == null || Servers.REGISTRY_ACCESS == null) {
            return null;
        }
        try {
            return (Object) Servers.REGISTRY_ACCESS.invokeExact(current);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Whether this is the server's main thread (false while no server runs).
    public static boolean isMainThread() {
        Object current = server;
        if (current == null || Servers.SAME_THREAD == null) {
            return false;
        }
        try {
            return (boolean) Servers.SAME_THREAD.invokeExact(current);
        } catch (Throwable throwable) {
            return false;
        }
    }

    public static boolean isRunning() {
        Object current = server;
        if (current == null || Servers.RUNNING == null) {
            return false;
        }
        try {
            return (boolean) Servers.RUNNING.invokeExact(current);
        } catch (Throwable throwable) {
            return false;
        }
    }

    // Runs on the main thread: at once when called there, otherwise queued. False when no server takes it.
    public static boolean execute(Runnable task) {
        Object current = server;
        if (current == null || Servers.EXECUTE == null) {
            return false;
        }
        try {
            Servers.EXECUTE.invokeExact(current, task);
            return true;
        } catch (Throwable throwable) {
            return false;
        }
    }

    // The server's view distance in chunks (vanilla has one for every level).
    public static int viewDistance() {
        Object current = server;
        if (current == null || Servers.VIEW_DISTANCE == null) {
            return 10;
        }
        try {
            return (int) Servers.VIEW_DISTANCE.invokeExact((Object) Servers.PLAYER_LIST_OF.invokeExact(current));
        } catch (Throwable throwable) {
            return 10;
        }
    }

    // ---- entities and players ----

    private static final class Entities {
        static final Class<?> ENTITY = Handles.type("net.minecraft.world.entity.Entity");
        static final Class<?> PLAYER = Handles.type("net.minecraft.world.entity.player.Player");
        static final Class<?> SERVER_PLAYER = Handles.type("net.minecraft.server.level.ServerPlayer");
        static final MethodHandle ID = Handles.getter(ENTITY, OBJ_TO_INT, "getId");
        static final MethodHandle UUID_OF = Handles.getter(ENTITY, OBJ_TO_OBJ, "getUUID");
        static final MethodHandle X = Handles.getter(ENTITY, OBJ_TO_DOUBLE, "getX");
        static final MethodHandle Y = Handles.getter(ENTITY, OBJ_TO_DOUBLE, "getY");
        static final MethodHandle Z = Handles.getter(ENTITY, OBJ_TO_DOUBLE, "getZ");
        static final MethodHandle EYE_Y = Handles.getter(ENTITY, OBJ_TO_DOUBLE, "getEyeY");
        static final MethodHandle YAW = Handles.getter(ENTITY, OBJ_TO_FLOAT, "getYRot");
        static final MethodHandle PITCH = Handles.getter(ENTITY, OBJ_TO_FLOAT, "getXRot");
        static final MethodHandle EYE_HEIGHT = Handles.getter(ENTITY, OBJ_TO_FLOAT, "getEyeHeight");
        static final MethodHandle VEHICLE = Handles.getter(ENTITY, OBJ_TO_OBJ, "getVehicle");
        static final MethodHandle PASSENGERS = Handles.getter(ENTITY, OBJ_TO_OBJ, "getPassengers");
        static final MethodHandle REMOVED = Handles.getter(ENTITY, OBJ_TO_BOOL, "isRemoved");
        static final MethodHandle NAME = Handles.getter(ENTITY, OBJ_TO_OBJ, "getScoreboardName");
        // level() since 1.20, getLevel() before; the field as a last resort.
        static final MethodHandle LEVEL = level();
        static final MethodHandle SPECTATOR = Handles.getter(PLAYER, OBJ_TO_BOOL, "isSpectator");
        // The distance the client asked for (1.20.2+); older versions do not keep it.
        static final MethodHandle CLIENT_VIEW = Handles.getter(SERVER_PLAYER, OBJ_TO_INT, "requestedViewDistance");
        static final MethodHandle LISTENER = Handles.fieldGetter(SERVER_PLAYER, OBJ_TO_OBJ, "connection");

        private static MethodHandle level() {
            MethodHandle method = Handles.getter(ENTITY, OBJ_TO_OBJ, "level", "getLevel");
            return method != null ? method : Handles.fieldGetter(ENTITY, OBJ_TO_OBJ, "level");
        }
    }

    private static final class Listeners {
        static final Class<?> GAME = Handles.type("net.minecraft.server.network.ServerGamePacketListenerImpl");
        static final Class<?> CONNECTION = Handles.type("net.minecraft.network.Connection");
        static final MethodHandle PLAYER = Handles.fieldGetter(GAME, OBJ_TO_OBJ, "player");
        // On the game listener itself before 1.20.2, on its ServerCommonPacketListenerImpl superclass since.
        static final MethodHandle CONNECTION_OF = Handles.fieldGetter(GAME, OBJ_TO_OBJ, "connection");
        static final MethodHandle AWAITING_TELEPORT = Handles.fieldGetter(GAME, OBJ_TO_INT, "awaitingTeleport");
        static final MethodHandle CHANNEL = Handles.fieldGetter(CONNECTION, OBJ_TO_OBJ, "channel");
        static final MethodHandle CONNECTED = Handles.getter(CONNECTION, OBJ_TO_BOOL, "isConnected");
    }

    // 1.20.1 and older run on SRG member names (m_19879_ instead of getId): the entity class is there, its accessors are not.
    public static boolean srgNames() {
        return Entities.ENTITY != null && Entities.ID == null;
    }

    // Why players cannot be read, or null.
    public static String playerProblem() {
        if (Entities.ENTITY == null || Entities.SERVER_PLAYER == null) {
            return "the Entity / ServerPlayer classes were not found";
        }
        if (Entities.ID == null || Entities.UUID_OF == null || Entities.X == null || Entities.EYE_Y == null || Entities.YAW == null || Entities.PITCH == null || Entities.LEVEL == null || Entities.LISTENER == null) {
            return "an entity accessor (getId, getUUID, getX, getEyeY, getYRot, getXRot, level, ServerPlayer.connection) was not found";
        }
        if (Listeners.PLAYER == null || Listeners.CONNECTION_OF == null || Listeners.CHANNEL == null) {
            return "the network listener's player / connection or the connection's channel was not found";
        }
        return null;
    }

    public static boolean isEntity(Object value) {
        return value != null && Entities.ENTITY != null && Entities.ENTITY.isInstance(value);
    }

    public static boolean isServerPlayer(Object value) {
        return value != null && Entities.SERVER_PLAYER != null && Entities.SERVER_PLAYER.isInstance(value);
    }

    public static int entityId(Object entity) {
        try {
            return (int) Entities.ID.invokeExact(entity);
        } catch (Throwable throwable) {
            return -1;
        }
    }

    public static UUID uuid(Object entity) {
        try {
            return (UUID) (Object) Entities.UUID_OF.invokeExact(entity);
        } catch (Throwable throwable) {
            return null;
        }
    }

    public static double x(Object entity) {
        try {
            return (double) Entities.X.invokeExact(entity);
        } catch (Throwable throwable) {
            return 0.0;
        }
    }

    public static double y(Object entity) {
        try {
            return (double) Entities.Y.invokeExact(entity);
        } catch (Throwable throwable) {
            return 0.0;
        }
    }

    public static double z(Object entity) {
        try {
            return (double) Entities.Z.invokeExact(entity);
        } catch (Throwable throwable) {
            return 0.0;
        }
    }

    public static double eyeY(Object entity) {
        try {
            return (double) Entities.EYE_Y.invokeExact(entity);
        } catch (Throwable throwable) {
            return y(entity);
        }
    }

    public static float yaw(Object entity) {
        try {
            return (float) Entities.YAW.invokeExact(entity);
        } catch (Throwable throwable) {
            return 0.0F;
        }
    }

    public static float pitch(Object entity) {
        try {
            return (float) Entities.PITCH.invokeExact(entity);
        } catch (Throwable throwable) {
            return 0.0F;
        }
    }

    public static double eyeHeight(Object entity) {
        try {
            return (float) Entities.EYE_HEIGHT.invokeExact(entity);
        } catch (Throwable throwable) {
            return 1.62;
        }
    }

    // The level an entity is in. A plain field read underneath: safe on any thread.
    public static Object level(Object entity) {
        try {
            return (Object) Entities.LEVEL.invokeExact(entity);
        } catch (Throwable throwable) {
            return null;
        }
    }

    public static Object vehicle(Object entity) {
        if (Entities.VEHICLE == null) {
            return null;
        }
        try {
            return (Object) Entities.VEHICLE.invokeExact(entity);
        } catch (Throwable throwable) {
            return null;
        }
    }

    public static List<?> passengers(Object entity) {
        if (Entities.PASSENGERS == null) {
            return Collections.emptyList();
        }
        try {
            Object value = (Object) Entities.PASSENGERS.invokeExact(entity);
            return value instanceof List<?> list ? list : Collections.emptyList();
        } catch (Throwable throwable) {
            return Collections.emptyList();
        }
    }

    public static boolean isRemoved(Object entity) {
        if (Entities.REMOVED == null) {
            return false;
        }
        try {
            return (boolean) Entities.REMOVED.invokeExact(entity);
        } catch (Throwable throwable) {
            return false;
        }
    }

    public static String name(Object entity) {
        if (entity == null) {
            return "?";
        }
        try {
            return String.valueOf((Object) Entities.NAME.invokeExact(entity));
        } catch (Throwable throwable) {
            return String.valueOf(uuid(entity));
        }
    }

    public static boolean isSpectator(Object player) {
        if (Entities.SPECTATOR == null) {
            return false;
        }
        try {
            return (boolean) Entities.SPECTATOR.invokeExact(player);
        } catch (Throwable throwable) {
            return false;
        }
    }

    // The view distance the client asked for, or -1 where the server does not keep it.
    public static int clientViewDistance(Object player) {
        if (Entities.CLIENT_VIEW == null) {
            return -1;
        }
        try {
            return (int) Entities.CLIENT_VIEW.invokeExact(player);
        } catch (Throwable throwable) {
            return -1;
        }
    }

    // A player's network listener (ServerGamePacketListenerImpl): it survives respawns, which replace the player object.
    public static Object listener(Object player) {
        try {
            return (Object) Entities.LISTENER.invokeExact(player);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // The player a network listener currently serves (the newest one after a respawn).
    public static Object listenerPlayer(Object listener) {
        if (listener == null || Listeners.PLAYER == null) {
            return null;
        }
        try {
            return (Object) Listeners.PLAYER.invokeExact(listener);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // The Connection behind a network listener.
    public static Object connection(Object listener) {
        if (listener == null || Listeners.CONNECTION_OF == null) {
            return null;
        }
        try {
            return (Object) Listeners.CONNECTION_OF.invokeExact(listener);
        } catch (Throwable throwable) {
            return null;
        }
    }

    public static io.netty.channel.Channel channel(Object connection) {
        if (connection == null || Listeners.CHANNEL == null) {
            return null;
        }
        try {
            return (io.netty.channel.Channel) (Object) Listeners.CHANNEL.invokeExact(connection);
        } catch (Throwable throwable) {
            return null;
        }
    }

    public static boolean isConnected(Object connection) {
        if (connection == null) {
            return false;
        }
        if (Listeners.CONNECTED == null) {
            return true;
        }
        try {
            return (boolean) Listeners.CONNECTED.invokeExact(connection);
        } catch (Throwable throwable) {
            return false;
        }
    }

    // How many teleports the server has sent this player: it goes up by one with every teleport, including those within a world.
    public static int teleportCount(Object listener) {
        if (listener == null || Listeners.AWAITING_TELEPORT == null) {
            return 0;
        }
        try {
            return (int) Listeners.AWAITING_TELEPORT.invokeExact(listener);
        } catch (Throwable throwable) {
            return 0;
        }
    }

    // ---- levels ----

    private static final class Levels {
        static final Class<?> LEVEL = Handles.type("net.minecraft.world.level.Level");
        static final Class<?> ENTITY = Handles.type("net.minecraft.world.entity.Entity");
        static final Class<?> AABB = Handles.type("net.minecraft.world.phys.AABB");
        // getEntity(UUID) is ServerLevel's own up to 1.21.4 and Level's from 1.21.5 on: looked up on ServerLevel, it is found in both.
        static final MethodHandle ENTITY_BY_UUID = Handles.virtual(Handles.type("net.minecraft.server.level.ServerLevel"), MethodType.methodType(Object.class, Object.class, UUID.class), new Class<?>[]{UUID.class}, "getEntity");
        static final MethodHandle ENTITIES = Handles.virtual(LEVEL, MethodType.methodType(Object.class, Object.class, Object.class, Object.class, Predicate.class), new Class<?>[]{ENTITY, AABB, Predicate.class}, "getEntities");
        static final MethodHandle NEW_AABB = aabbConstructor();

        private static MethodHandle aabbConstructor() {
            if (AABB == null) {
                return null;
            }
            try {
                return java.lang.invoke.MethodHandles.publicLookup().findConstructor(AABB, MethodType.methodType(void.class, double.class, double.class, double.class, double.class, double.class, double.class)).asType(MethodType.methodType(Object.class, double.class, double.class, double.class, double.class, double.class, double.class));
            } catch (ReflectiveOperationException | RuntimeException exception) {
                return null;
            }
        }
    }

    // Why entities cannot be found by their UUID (hidden ones are brought back through the tracker that way), or null.
    public static String entityLookupProblem() {
        return Levels.ENTITY_BY_UUID == null ? "ServerLevel.getEntity(UUID) was not found" : null;
    }

    // The entity with this UUID in any level, or null. Main thread only.
    public static Object entity(UUID uuid) {
        return entity(null, uuid);
    }

    // The same, looking in this level first (where it nearly always is), then in the others.
    public static Object entity(Object level, UUID uuid) {
        if (uuid == null || Levels.ENTITY_BY_UUID == null) {
            return null;
        }
        Object found = entityIn(level, uuid);
        if (found != null) {
            return found;
        }
        Object current = server;
        if (current == null || Servers.LEVELS == null) {
            return null;
        }
        try {
            Object levels = (Object) Servers.LEVELS.invokeExact(current);
            if (levels instanceof Iterable<?> iterable) {
                for (Object other : iterable) {
                    if (other != level) {
                        found = entityIn(other, uuid);
                        if (found != null) {
                            return found;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // treated as not found
        }
        return null;
    }

    private static Object entityIn(Object level, UUID uuid) {
        if (level == null) {
            return null;
        }
        try {
            return (Object) Levels.ENTITY_BY_UUID.invokeExact(level, uuid);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Entities in a box around a point, except one, that pass the filter: a fresh list from the level. Main thread only.
    @SuppressWarnings("unchecked")
    public static List<Object> entitiesAround(Object level, Object except, double x, double y, double z, double radius, Predicate<Object> filter) {
        if (Levels.ENTITIES == null || Levels.NEW_AABB == null) {
            throw new IllegalStateException("Level.getEntities(Entity, AABB, Predicate) or the AABB constructor was not found");
        }
        try {
            Object box = (Object) Levels.NEW_AABB.invokeExact(x - radius, y - radius, z - radius, x + radius, y + radius, z + radius);
            Object list = (Object) Levels.ENTITIES.invokeExact(level, except, box, (Predicate<?>) filter);
            return list instanceof List<?> found ? (List<Object>) found : new ArrayList<>();
        } catch (RuntimeException | Error exception) {
            throw exception;
        } catch (Throwable throwable) {
            throw new IllegalStateException(throwable);
        }
    }
}
