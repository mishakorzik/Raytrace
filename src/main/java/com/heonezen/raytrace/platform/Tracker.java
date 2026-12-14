package com.heonezen.raytrace.platform;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.Map;

// The server's entity tracker (ChunkMap.TrackedEntity): which players have an entity, and the calls that hand it to them.
public final class Tracker {

    private static final MethodType OBJ_TO_OBJ = MethodType.methodType(Object.class, Object.class);
    private static final MethodType OBJ_OBJ_TO_VOID = MethodType.methodType(void.class, Object.class, Object.class);

    private static final Class<?> SERVER_LEVEL = Handles.type("net.minecraft.server.level.ServerLevel");
    private static final Class<?> CHUNK_CACHE = Handles.type("net.minecraft.server.level.ServerChunkCache");
    private static final Class<?> CHUNK_MAP = Handles.type("net.minecraft.server.level.ChunkMap");
    private static final Class<?> TRACKED = Handles.type("net.minecraft.server.level.ChunkMap$TrackedEntity");
    private static final Class<?> SERVER_PLAYER = Handles.type("net.minecraft.server.level.ServerPlayer");
    private static final MethodHandle CHUNK_SOURCE = Handles.getter(SERVER_LEVEL, OBJ_TO_OBJ, "getChunkSource");
    private static final MethodHandle CHUNK_MAP_OF = Handles.fieldGetter(CHUNK_CACHE, OBJ_TO_OBJ, "chunkMap");
    private static final MethodHandle ENTITY_MAP = Handles.fieldGetter(CHUNK_MAP, OBJ_TO_OBJ, "entityMap");
    private static final MethodHandle REMOVE_PLAYER = Handles.virtual(TRACKED, OBJ_OBJ_TO_VOID, new Class<?>[]{SERVER_PLAYER}, "removePlayer");
    private static final MethodHandle UPDATE_PLAYER = Handles.virtual(TRACKED, OBJ_OBJ_TO_VOID, new Class<?>[]{SERVER_PLAYER}, "updatePlayer");

    private Tracker() {}

    // Why the tracker cannot be used, or null.
    public static String problem() {
        if (CHUNK_SOURCE == null || CHUNK_MAP_OF == null || ENTITY_MAP == null) {
            return "ServerLevel.getChunkSource, ServerChunkCache.chunkMap or ChunkMap.entityMap was not found";
        }
        if (REMOVE_PLAYER == null || UPDATE_PLAYER == null) {
            return "ChunkMap.TrackedEntity.removePlayer / updatePlayer was not found";
        }
        return null;
    }

    // Makes the tracker forget the viewer for this entity and take it on again: the client gets the entity's current spawn, data,
    // equipment and passengers, as when it first came into range (and nothing when it is out of range now). Main thread only.
    // Returns null on success, otherwise what failed.
    public static String resend(Object viewer, Object entity) {
        String problem = problem();
        if (problem != null) {
            return problem;
        }
        Object level = Game.level(entity);
        if (level == null || !SERVER_LEVEL.isInstance(level)) {
            return "the entity is not in a server level";
        }
        try {
            Object source = (Object) CHUNK_SOURCE.invokeExact(level);
            Object chunkMap = (Object) CHUNK_MAP_OF.invokeExact(source);
            Object entities = (Object) ENTITY_MAP.invokeExact(chunkMap);
            int entityId = Game.entityId(entity);
            // The game keeps an Int2ObjectMap: looked up by the primitive id, with no boxed key.
            Object tracked = entities instanceof Int2ObjectMap<?> byId ? byId.get(entityId) : entities instanceof Map<?, ?> map ? map.get(entityId) : null;
            if (tracked == null) {
                return "the entity is not tracked";
            }
            REMOVE_PLAYER.invokeExact(tracked, viewer);
            UPDATE_PLAYER.invokeExact(tracked, viewer);
            return null;
        } catch (Throwable throwable) {
            return String.valueOf(throwable);
        }
    }
}
