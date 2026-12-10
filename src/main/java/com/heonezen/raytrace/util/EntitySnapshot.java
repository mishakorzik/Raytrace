package com.heonezen.raytrace.util;

import com.heonezen.raytrace.platform.Handles;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.UUID;

// Immutable entity data for the visibility checks, read straight from the server's entity object.
public record EntitySnapshot(UUID uuid, int entityId, double x, double y, double z, double width, double height, EntityKind kind, boolean valid) {

    private static final MethodType OBJ_TO_OBJ = MethodType.methodType(Object.class, Object.class);
    private static final MethodType OBJ_TO_INT = MethodType.methodType(int.class, Object.class);
    private static final MethodType OBJ_TO_DOUBLE = MethodType.methodType(double.class, Object.class);
    private static final MethodType OBJ_TO_BOOL = MethodType.methodType(boolean.class, Object.class);

    private static final Class<?> NMS_ENTITY = Handles.type("net.minecraft.world.entity.Entity");

    private static final MethodHandle GET_ID = Handles.getter(NMS_ENTITY, OBJ_TO_INT, "getId");
    private static final MethodHandle GET_UUID = Handles.getter(NMS_ENTITY, OBJ_TO_OBJ, "getUUID");
    private static final MethodHandle GET_X = Handles.getter(NMS_ENTITY, OBJ_TO_DOUBLE, "getX");
    private static final MethodHandle GET_Y = Handles.getter(NMS_ENTITY, OBJ_TO_DOUBLE, "getY");
    private static final MethodHandle GET_Z = Handles.getter(NMS_ENTITY, OBJ_TO_DOUBLE, "getZ");
    // Floats on the server; widened by the handle.
    private static final MethodHandle GET_WIDTH = Handles.getter(NMS_ENTITY, OBJ_TO_DOUBLE, "getBbWidth");
    private static final MethodHandle GET_HEIGHT = Handles.getter(NMS_ENTITY, OBJ_TO_DOUBLE, "getBbHeight");
    private static final MethodHandle IS_REMOVED = Handles.getter(NMS_ENTITY, OBJ_TO_BOOL, "isRemoved");
    private static final MethodHandle IS_ALIVE = Handles.getter(NMS_ENTITY, OBJ_TO_BOOL, "isAlive");
    // level() since 1.20, getLevel() before; a field read either way.
    private static final MethodHandle GET_LEVEL = level();

    private static MethodHandle level() {
        MethodHandle method = Handles.getter(NMS_ENTITY, OBJ_TO_OBJ, "level", "getLevel");
        return method != null ? method : Handles.fieldGetter(NMS_ENTITY, OBJ_TO_OBJ, "level");
    }

    private static final boolean AVAILABLE = NMS_ENTITY != null && GET_ID != null && GET_UUID != null && GET_X != null && GET_Y != null && GET_Z != null && GET_WIDTH != null && GET_HEIGHT != null;

    // Whether entities can be read on this server.
    public static boolean available() {
        return AVAILABLE;
    }

    // The server level an entity is in, or null. Never checks the thread.
    public static Object levelOf(Object entity) {
        if (entity == null || GET_LEVEL == null) {
            return null;
        }
        try {
            return (Object) GET_LEVEL.invokeExact(entity);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Reads a snapshot, or returns null when the object is not a server entity.
    public static EntitySnapshot read(Object entity) {
        if (!AVAILABLE || entity == null || !NMS_ENTITY.isInstance(entity)) {
            return null;
        }
        return readHandle(entity);
    }

    // Reads a snapshot from the server-side entity object directly.
    public static EntitySnapshot readHandle(Object handle) {
        if (!AVAILABLE || handle == null) {
            return null;
        }
        try {
            UUID uuid = (UUID) (Object) GET_UUID.invokeExact(handle);
            int id = (int) GET_ID.invokeExact(handle);
            double x = (double) GET_X.invokeExact(handle);
            double y = (double) GET_Y.invokeExact(handle);
            double z = (double) GET_Z.invokeExact(handle);
            double height = (double) GET_HEIGHT.invokeExact(handle);
            double width = (double) GET_WIDTH.invokeExact(handle);
            boolean removed = IS_REMOVED != null && (boolean) IS_REMOVED.invokeExact(handle);
            boolean alive = IS_ALIVE == null || (boolean) IS_ALIVE.invokeExact(handle);
            return new EntitySnapshot(uuid, id, x, y, z, width, height, EntityKinds.of(handle.getClass()), !removed && alive);
        } catch (Throwable throwable) {
            return null;
        }
    }
}
