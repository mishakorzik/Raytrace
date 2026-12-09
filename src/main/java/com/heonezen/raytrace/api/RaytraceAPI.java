package com.heonezen.raytrace.api;

import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.engine.RaytraceEngine;
import com.heonezen.raytrace.platform.Game;
import com.heonezen.raytrace.platform.GameWorld;

// Public API for other mods. Players, entities and levels are the game's own objects (ServerPlayer, Entity, ServerLevel), passed as
// Object so this works the same on every game version. Reads are thread-safe; forceRevealBlock and resetPlayer must run on the
// server's main thread.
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
            throw new IllegalArgumentException("viewer must be a ServerPlayer, got " + (viewer == null ? "null" : viewer.getClass().getName()));
        }
        return viewer;
    }

    // Whether this viewer (a ServerPlayer) is exempt (spectator or raytrace.bypass; the permission is re-read every 2 s).
    public boolean isBypassed(Object player) {
        return engine.isBypassedCached(player(player));
    }

    // Whether the block at the given coordinates currently shows real data to this viewer, i.e. its terrain cell has been earned.
    public boolean isBlockVisible(Object viewer, int x, int y, int z) {
        return engine.isBlockVisible(player(viewer), x, y, z);
    }

    // Whether the block at the given coordinates is currently masked for this viewer.
    public boolean isBlockHidden(Object viewer, int x, int y, int z) {
        return !isBlockVisible(viewer, x, y, z);
    }

    // Whether this entity (an Entity) is currently withheld from this viewer.
    public boolean isEntityHidden(Object viewer, Object entity) {
        return entity != null && engine.isEntityIdHidden(player(viewer), Game.entityId(entity));
    }

    // Whether this entity is currently visible to this viewer.
    public boolean isEntityVisible(Object viewer, Object entity) {
        return entity != null && !isEntityHidden(viewer, entity);
    }

    // Whether the protection is enabled in this level (a ServerLevel).
    public boolean isWorldProtected(Object level) {
        GameWorld world = GameWorld.of(level);
        return world != null && config.worldSettings(world).enabled();
    }

    // Reveals the cell containing this block to this viewer now. Main thread.
    public void forceRevealBlock(Object viewer, int x, int y, int z) {
        engine.forceRevealBlock(player(viewer), x, y, z);
    }

    // Re-evaluates everything for this viewer, as on teleport. Main thread.
    public void resetPlayer(Object player) {
        engine.resetPlayer(player(player));
    }
}
