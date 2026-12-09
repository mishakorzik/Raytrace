package com.heonezen.raytrace.platform;

import com.heonezen.raytrace.util.NmsBlockReader;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;

// Block placements, as the plugin got them from BlockPlaceEvent. Fabric reports only the click (UseBlockCallback, before the game
// acts on it), so the clicked block and the one in front of the clicked face are noted with what they hold, and at the start of
// the next server tick - before that tick sends the block changes out - a block that changed is shown to the player who placed it.
// Main thread only.
public final class Placements {

    // Receives each placed block.
    @FunctionalInterface
    public interface Reveal {
        void reveal(Object player, int x, int y, int z);
    }

    private record Pending(Object player, Object level, int x, int y, int z, Object before) {}

    // At most this many blocks wait per tick: a client sending clicks in a flood cannot grow the list.
    private static final int MAX_PENDING = 64;
    private static final List<Pending> PENDING = new ArrayList<>();

    private static final MethodType OBJ_TO_OBJ = MethodType.methodType(Object.class, Object.class);
    private static final MethodType OBJ_TO_INT = MethodType.methodType(int.class, Object.class);
    private static final Class<?> HIT = Handles.type("net.minecraft.world.phys.BlockHitResult");
    private static final Class<?> VEC3I = Handles.type("net.minecraft.core.Vec3i");
    private static final Class<?> DIRECTION = Handles.type("net.minecraft.core.Direction");
    private static final MethodHandle HIT_POS = Handles.getter(HIT, OBJ_TO_OBJ, "getBlockPos");
    private static final MethodHandle HIT_FACE = Handles.getter(HIT, OBJ_TO_OBJ, "getDirection");
    private static final MethodHandle POS_X = Handles.getter(VEC3I, OBJ_TO_INT, "getX");
    private static final MethodHandle POS_Y = Handles.getter(VEC3I, OBJ_TO_INT, "getY");
    private static final MethodHandle POS_Z = Handles.getter(VEC3I, OBJ_TO_INT, "getZ");
    private static final MethodHandle STEP_X = Handles.getter(DIRECTION, OBJ_TO_INT, "getStepX");
    private static final MethodHandle STEP_Y = Handles.getter(DIRECTION, OBJ_TO_INT, "getStepY");
    private static final MethodHandle STEP_Z = Handles.getter(DIRECTION, OBJ_TO_INT, "getStepZ");

    private Placements() {}

    // A block position as {x, y, z}, or null.
    public static int[] blockPos(Object position) {
        if (position == null || POS_X == null || POS_Y == null || POS_Z == null) {
            return null;
        }
        try {
            return new int[]{(int) POS_X.invokeExact(position), (int) POS_Y.invokeExact(position), (int) POS_Z.invokeExact(position)};
        } catch (Throwable throwable) {
            return null;
        }
    }

    // Notes the blocks a click on a block face may change: the clicked block itself (a replaced plant, a slab made double) and the
    // one in front of the face (a block placed against it).
    public static void remember(Object player, Object hit) {
        if (hit == null || HIT_POS == null || HIT_FACE == null || STEP_X == null || PENDING.size() + 2 > MAX_PENDING) {
            return;
        }
        Object level = Game.level(player);
        GameWorld world = GameWorld.of(level);
        if (world == null) {
            return;
        }
        try {
            int[] clicked = blockPos((Object) HIT_POS.invokeExact(hit));
            Object face = (Object) HIT_FACE.invokeExact(hit);
            if (clicked == null || face == null) {
                return;
            }
            note(player, level, world, clicked[0], clicked[1], clicked[2]);
            note(player, level, world, clicked[0] + (int) STEP_X.invokeExact(face), clicked[1] + (int) STEP_Y.invokeExact(face), clicked[2] + (int) STEP_Z.invokeExact(face));
        } catch (Throwable ignored) {
            // an unreadable click is simply not followed
        }
    }

    private static void note(Object player, Object level, GameWorld world, int x, int y, int z) {
        if (y < world.getMinHeight() || y >= world.getMaxHeight()) {
            return;
        }
        Object chunk = world.chunkAt(x >> 4, z >> 4);
        if (chunk == null) {
            return;
        }
        PENDING.add(new Pending(player, level, x, y, z, NmsBlockReader.stateAt(chunk, x & 15, y, z & 15)));
    }

    // Hands every noted block that changed since its click to reveal, then forgets them all.
    public static void drain(Reveal reveal) {
        if (PENDING.isEmpty()) {
            return;
        }
        for (int i = 0; i < PENDING.size(); i++) {
            Pending pending = PENDING.get(i);
            if (Game.level(pending.player()) != pending.level()) {
                continue;
            }
            Object chunk = GameWorld.of(pending.level()).chunkAt(pending.x() >> 4, pending.z() >> 4);
            Object now = chunk == null ? null : NmsBlockReader.stateAt(chunk, pending.x() & 15, pending.y(), pending.z() & 15);
            if (now != null && now != pending.before()) {
                reveal.reveal(pending.player(), pending.x(), pending.y(), pending.z());
            }
        }
        PENDING.clear();
    }

    public static void clear() {
        PENDING.clear();
    }
}
