package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.platform.Game;
import com.heonezen.raytrace.platform.GameWorld;
import com.heonezen.raytrace.util.BlockRay;

// Where a player's eyes are and where they look, read once per tick into an object the player keeps (tick thread only): it
// takes the place of the plugin's per-tick Location, without allocating one.
final class Eye {

    double x;
    double y;
    double z;
    float yaw;
    float pitch;
    GameWorld world;
    // The level the world was looked up for, so the lookup is repeated only when the player changed level.
    private Object level;

    Eye read(Object player) {
        x = Game.x(player);
        y = Game.eyeY(player);
        z = Game.z(player);
        yaw = Game.yaw(player);
        pitch = Game.pitch(player);
        Object current = Game.level(player);
        if (current != level || world == null) {
            level = current;
            world = GameWorld.of(current);
        }
        return this;
    }

    int blockX() {
        return BlockRay.floor(x);
    }

    int blockY() {
        return BlockRay.floor(y);
    }

    int blockZ() {
        return BlockRay.floor(z);
    }
}
