package com.heonezen.raytrace.api;

import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.engine.RaytraceEngine;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

// Public API for other plugins. Every method may be called from any thread: reads answer at once, and forceRevealBlock and
// resetPlayer run at once on the thread that owns the player (the main thread before Folia) or are handed to it from any other.
public final class RaytraceAPI {

    private static volatile RaytraceAPI instance;

    private final RaytraceEngine engine;
    private final RaytraceConfig config;

    // Created by RaytracePlugin. Do not construct your own instance.
    public RaytraceAPI(RaytraceEngine engine, RaytraceConfig config) {
        this.engine = engine;
        this.config = config;
    }

    // Called by RaytracePlugin on enable/disable. Not intended for other plugins.
    public static void setInstance(RaytraceAPI api) {
        instance = api;
    }

    // The current API instance, or null if Raytrace is not enabled.
    public static RaytraceAPI get() {
        return instance;
    }

    // Whether Raytrace is enabled and this API can be used.
    public static boolean isAvailable() {
        return get() != null;
    }

    // A missing player is a mistake worth naming, not a NullPointerException from inside the engine.
    private static Player player(Player viewer) {
        if (viewer == null) {
            throw new IllegalArgumentException("viewer must be a Player, got null");
        }
        return viewer;
    }

    // Whether this viewer is exempt (spectator or raytrace.bypass; the permission is re-read every 2 s).
    public boolean isBypassed(Player player) {
        return engine.isBypassedCached(player(player));
    }

    // Whether this viewer's client has the real block at these coordinates right now: true in a world without terrain masking, above
    // the masked terrain, in a cell the viewer has earned, and for an exempt viewer; false where the client is sent a fake block.
    public boolean isBlockVisible(Player viewer, int x, int y, int z) {
        return engine.isBlockVisible(player(viewer), x, y, z);
    }

    // Whether the block at the given coordinates is currently masked (sent as a fake block) for this viewer.
    public boolean isBlockHidden(Player viewer, int x, int y, int z) {
        return !isBlockVisible(viewer, x, y, z);
    }

    // Whether this entity is currently withheld from this viewer. False for null.
    public boolean isEntityHidden(Player viewer, Entity entity) {
        Player checked = player(viewer);
        return entity != null && engine.isEntityIdHidden(checked, entity.getEntityId());
    }

    // Whether Raytrace lets this viewer have this entity (whether the server tracks it for them is the server's own business).
    // False for null.
    public boolean isEntityVisible(Player viewer, Entity entity) {
        return entity != null && !isEntityHidden(viewer, entity);
    }

    // Whether the protection is enabled in this world. False for null.
    public boolean isWorldProtected(World world) {
        return world != null && config.worldSettings(world).enabled();
    }

    // Reveals the cell containing this block to this viewer: at once on the player's thread, on its next turn from any other.
    public void forceRevealBlock(Player viewer, int x, int y, int z) {
        Player checked = player(viewer);
        engine.runForPlayer(checked, () -> engine.forceRevealBlock(checked, x, y, z));
    }

    // Re-evaluates everything for this viewer, as on a teleport: at once on the player's thread, on its next turn from any other.
    public void resetPlayer(Player player) {
        Player checked = player(player);
        engine.runForPlayer(checked, () -> engine.resetPlayer(checked));
    }
}
