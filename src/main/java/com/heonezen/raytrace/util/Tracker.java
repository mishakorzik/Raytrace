package com.heonezen.raytrace.util;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

// The server's entity tracker (ChunkMap.TrackedEntity): re-sends an entity to one viewer directly without toggling Bukkit
// hideEntity/showEntity (which fires events, touches CraftPlayer.hiddenEntities and flickers the tab list).
public final class Tracker {

    private static final MethodType OBJ_TO_OBJ = MethodType.methodType(Object.class, Object.class);
    private static final MethodType OBJ_OBJ_TO_VOID = MethodType.methodType(void.class, Object.class, Object.class);

    private static final Class<?> ENTITY = load("net.minecraft.world.entity.Entity");
    private static final Class<?> SERVER_LEVEL = load("net.minecraft.server.level.ServerLevel");
    private static final Class<?> CHUNK_CACHE = load("net.minecraft.server.level.ServerChunkCache");
    private static final Class<?> CHUNK_MAP = load("net.minecraft.server.level.ChunkMap");
    private static final Class<?> TRACKED = load("net.minecraft.server.level.ChunkMap$TrackedEntity");
    private static final Class<?> SERVER_PLAYER = load("net.minecraft.server.level.ServerPlayer");
    // Paper 1.21+ / Folia (Moonrise) keep the tracker directly on Entity; older Paper used Entity.tracker; vanilla uses ChunkMap.entityMap.
    private static final MethodHandle ENTITY_TRACKER = firstNonNull(
            method(ENTITY, OBJ_TO_OBJ, "moonrise$getTrackedEntity"),
            field(ENTITY, "tracker", "trackedEntity")
    );
    private static final MethodHandle CHUNK_SOURCE = method(SERVER_LEVEL, OBJ_TO_OBJ, "getChunkSource");
    private static final MethodHandle CHUNK_MAP_OF = field(CHUNK_CACHE, "chunkMap");
    private static final MethodHandle ENTITY_MAP = field(CHUNK_MAP, "entityMap");
    private static final MethodHandle REMOVE_PLAYER = virtual(TRACKED, OBJ_OBJ_TO_VOID, new Class<?>[]{SERVER_PLAYER}, "removePlayer");
    private static final MethodHandle UPDATE_PLAYER = virtual(TRACKED, OBJ_OBJ_TO_VOID, new Class<?>[]{SERVER_PLAYER}, "updatePlayer");

    private Tracker() {}

    // Why the tracker cannot be used, or null.
    public static String problem() {
        if (ENTITY_TRACKER == null && (CHUNK_SOURCE == null || CHUNK_MAP_OF == null || ENTITY_MAP == null)) {
            return "Entity.moonrise$getTrackedEntity / Entity.tracker and ChunkMap.entityMap were not found";
        }
        if (REMOVE_PLAYER == null || UPDATE_PLAYER == null) {
            return "ChunkMap.TrackedEntity.removePlayer / updatePlayer was not found";
        }
        return null;
    }

    // Makes the tracker forget the viewer for this entity and take it on again: the client gets the entity's current spawn, data,
    // equipment and passengers, as when it first came into range. Owning thread only.
    // Returns null on success, otherwise what failed.
    public static String resend(Object viewerHandle, Object entityHandle, int entityId) {
        String problem = problem();
        if (problem != null) {
            return problem;
        }
        if (viewerHandle == null || entityHandle == null) {
            return "missing server entity handle";
        }
        if (!SERVER_PLAYER.isInstance(viewerHandle)) {
            return "viewer is not a server player";
        }
        try {
            Object tracked = trackedEntity(entityHandle, entityId);
            if (tracked == null) {
                return "the entity is not tracked";
            }
            REMOVE_PLAYER.invokeExact(tracked, viewerHandle);
            UPDATE_PLAYER.invokeExact(tracked, viewerHandle);
            return null;
        } catch (Throwable throwable) {
            return String.valueOf(throwable);
        }
    }

    private static Object trackedEntity(Object entityHandle, int entityId) throws Throwable {
        if (ENTITY_TRACKER != null) {
            return (Object) ENTITY_TRACKER.invokeExact(entityHandle);
        }
        Object level = EntitySnapshot.levelOfHandle(entityHandle);
        if (level == null || !SERVER_LEVEL.isInstance(level)) {
            return null;
        }
        Object source = (Object) CHUNK_SOURCE.invokeExact(level);
        Object chunkMap = (Object) CHUNK_MAP_OF.invokeExact(source);
        Object entities = (Object) ENTITY_MAP.invokeExact(chunkMap);
        return entities instanceof Int2ObjectMap<?> byId ? byId.get(entityId) : entities instanceof Map<?, ?> map ? map.get(entityId) : null;
    }

    private static MethodHandle firstNonNull(MethodHandle first, MethodHandle second) {
        return first != null ? first : second;
    }

    private static Class<?> load(String name) {
        try {
            return Mappings.forName(name, false, Tracker.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError exception) {
            return null;
        }
    }

    private static MethodHandle method(Class<?> owner, MethodType type, String... names) {
        if (owner == null) {
            return null;
        }
        for (String name : names) {
            try {
                Method found = Mappings.method(owner, name);
                found.setAccessible(true);
                return MethodHandles.lookup().unreflect(found).asType(type);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // next name
            }
        }
        return null;
    }

    private static MethodHandle virtual(Class<?> owner, MethodType type, Class<?>[] params, String... names) {
        if (owner == null) {
            return null;
        }
        for (Class<?> param : params) {
            if (param == null) {
                return null;
            }
        }
        for (String name : names) {
            try {
                Method found = Mappings.method(owner, name, params);
                found.setAccessible(true);
                return MethodHandles.lookup().unreflect(found).asType(type);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // next name
            }
        }
        return null;
    }

    private static MethodHandle field(Class<?> owner, String... names) {
        if (owner == null) {
            return null;
        }
        for (String name : names) {
            Class<?> current = owner;
            while (current != null) {
                try {
                    Field found = Mappings.declaredField(current, name);
                    found.setAccessible(true);
                    return MethodHandles.lookup().unreflectGetter(found).asType(OBJ_TO_OBJ);
                } catch (NoSuchFieldException ignored) {
                    current = current.getSuperclass();
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    break;
                }
            }
        }
        return null;
    }
}
