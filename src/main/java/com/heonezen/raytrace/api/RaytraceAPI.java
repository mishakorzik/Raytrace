package com.heonezen.raytrace.api;

import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.engine.RaytraceEngine;
import com.heonezen.raytrace.platform.Game;
import com.heonezen.raytrace.platform.GameWorld;

// Public API for other mods. Players, entities and levels are the game's own objects (ServerPlayer, Entity, ServerLevel), passed as
// Object so this works the same on every game version. Every method may be called from any thread: reads answer at once, and
// forceRevealBlock and resetPlayer run at once on the server's main thread or are handed to it from any other.
public final class RaytraceAPI {

    private static volatile RaytraceAPI instance;

    private final RaytraceEngine engine;
    private final RaytraceConfig config;

    // Created by the mod. Do not construct your own instance.
    public RaytraceAPI(RaytraceEngine engine, RaytraceConfig config) {
        this.engine = engine;
        this.config = config;
    }

    // Called by the mod on server start and stop. Not intended for other mods.
    public static void setInstance(RaytraceAPI api) {
        instance = api;
    }

    // The current API instance, or null if Raytrace is not running.
    public static RaytraceAPI get() {
        return instance;
    }

    // Whether Raytrace is running and this API can be used.
    public static boolean isAvailable() {
        return get() != null;
    }

    // The game objects are passed as Object so this works on every version; a wrong one is a mistake worth naming, not a
    // NullPointerException from inside the engine.
    private static Object player(Object viewer) {
        if (!Game.isServerPlayer(viewer)) {
            throw new IllegalArgumentException("viewer must be a ServerPlayer, got " + typeOf(viewer));
        }
        return viewer;
    }

    private static String typeOf(Object value) {
        return value == null ? "null" : value.getClass().getName();
    }

    // Whether this viewer (a ServerPlayer) is exempt (spectator or raytrace.bypass; the permission is re-read every 2 s).
    public boolean isBypassed(Object player) {
        return engine.isBypassedCached(player(player));
    }

    // Whether this viewer's client has the real block at these coordinates right now: true in a world without terrain masking, above
    // the masked terrain, in a cell the viewer has earned, and for an exempt viewer; false where the client is sent a fake block.
    public boolean isBlockVisible(Object viewer, int x, int y, int z) {
        return engine.isBlockVisible(player(viewer), x, y, z);
    }

    // Whether the block at the given coordinates is currently masked (sent as a fake block) for this viewer.
    public boolean isBlockHidden(Object viewer, int x, int y, int z) {
        return !isBlockVisible(viewer, x, y, z);
    }

    // Whether this entity (an Entity) is currently withheld from this viewer. False for null.
    public boolean isEntityHidden(Object viewer, Object entity) {
        Object player = player(viewer);
        if (entity == null) {
            return false;
        }
        if (!Game.isEntity(entity)) {
            throw new IllegalArgumentException("entity must be an Entity, got " + typeOf(entity));
        }
        return engine.isEntityIdHidden(player, Game.entityId(entity));
    }

    // Whether Raytrace lets this viewer have this entity (whether the server tracks it for them is the server's own business).
    // False for null.
    public boolean isEntityVisible(Object viewer, Object entity) {
        return entity != null && !isEntityHidden(viewer, entity);
    }

    // Whether the protection is enabled in this level (a ServerLevel). False for null.
    public boolean isWorldProtected(Object level) {
        if (level == null) {
            return false;
        }
        if (!GameWorld.isServerLevel(level)) {
            throw new IllegalArgumentException("level must be a ServerLevel, got " + typeOf(level));
        }
        return config.worldSettings(GameWorld.of(level)).enabled();
    }

    // Reveals the cell containing this block to this viewer: at once on the main thread, on its next turn from any other.
    public void forceRevealBlock(Object viewer, int x, int y, int z) {
        Object player = player(viewer);
        Game.runOnMainThread(() -> engine.forceRevealBlock(player, x, y, z));
    }

    // Re-evaluates everything for this viewer, as on a teleport: at once on the main thread, on its next turn from any other.
    public void resetPlayer(Object player) {
        Object checked = player(player);
        Game.runOnMainThread(() -> engine.resetPlayer(checked));
    }
}
