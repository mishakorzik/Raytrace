package com.heonezen.raytrace.platform;

import com.heonezen.raytrace.util.EntityKind;
import com.heonezen.raytrace.util.EntityKinds;
import com.heonezen.raytrace.util.Mappings;

import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;

// The hiding category of every entity type. A spawn packet names only the entity's type, and the game's EntityType says nothing about
// what kind of entity it makes, so one instance of each type is made once at start-up (never added to a world) and its class decides.
public final class EntityTypes {

    private static volatile Map<Object, EntityKind> kinds = Map.of();

    private EntityTypes() {}

    // Surveys every registered entity type in this level (server start, main thread). Returns how many were classified.
    public static synchronized int survey(Object level) {
        Object registry = Handles.staticValue("net.minecraft.core.registries.BuiltInRegistries", "ENTITY_TYPE");
        if (registry == null) {
            registry = Handles.staticValue("net.minecraft.core.Registry", "ENTITY_TYPE");
        }
        if (!(registry instanceof Iterable<?> types) || level == null) {
            return 0;
        }
        Creator creator = Creator.find();
        Map<Object, EntityKind> result = new IdentityHashMap<>();
        for (Object type : types) {
            EntityKind kind = creator == null ? null : creator.kindOf(type, level);
            if (kind == null) {
                kind = byName(type);
            }
            if (kind != null) {
                result.put(type, kind);
            }
        }
        kinds = result;
        return result.size();
    }

    // The category of a surveyed entity type, or null.
    public static EntityKind kindOf(Object type) {
        return type == null ? null : kinds.get(type);
    }

    // Types the game cannot make on their own (players, fishing hooks): known by name.
    private static EntityKind byName(Object type) {
        Object id = NameOf.descriptionId(type);
        String text = id == null ? String.valueOf(type) : id.toString();
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".player") || lower.endsWith(":player")) {
            return EntityKind.PLAYER;
        }
        if (lower.endsWith(".fishing_bobber") || lower.endsWith(":fishing_bobber")) {
            return EntityKind.PROJECTILE;
        }
        return null;
    }

    private static final class NameOf {
        static Object descriptionId(Object type) {
            return com.heonezen.raytrace.protocol.NativeProtocol.invokeIfPresent(type, "getDescriptionId");
        }
    }

    // EntityType.create(Level) before 1.21.2, create(Level, EntitySpawnReason) since.
    private record Creator(Method method, Object reason) {

        static Creator find() {
            Class<?> entityType = Handles.type("net.minecraft.world.entity.EntityType");
            Class<?> level = Handles.type("net.minecraft.world.level.Level");
            if (entityType == null || level == null) {
                return null;
            }
            Class<?> reasonClass = Handles.type("net.minecraft.world.entity.EntitySpawnReason");
            if (reasonClass != null) {
                try {
                    Method method = Mappings.anyMethod(entityType, "create", level, reasonClass);
                    Object reason = Handles.staticValue(reasonClass, "LOAD");
                    if (reason != null) {
                        return new Creator(method, reason);
                    }
                } catch (ReflectiveOperationException ignored) {
                    // the older form below
                }
            }
            try {
                return new Creator(Mappings.anyMethod(entityType, "create", level), null);
            } catch (ReflectiveOperationException exception) {
                return null;
            }
        }

        EntityKind kindOf(Object type, Object level) {
            try {
                Object entity = reason == null ? method.invoke(type, level) : method.invoke(type, level, reason);
                return entity == null ? null : EntityKinds.of(entity.getClass());
            } catch (Throwable throwable) {
                // A type that cannot be made on its own: left to its name, or unclassified (never hidden).
                return null;
            }
        }
    }
}
