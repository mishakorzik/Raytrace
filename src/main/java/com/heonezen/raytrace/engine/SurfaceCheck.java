package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.config.WorldSettings;
import com.heonezen.raytrace.platform.BlockStates;
import com.heonezen.raytrace.platform.GameWorld;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

// A made-up column of blocks for the surface self-checks: a world of its own (Y -64 to 320) whose every column at x 0 is this one,
// read by exactly the code that reads real chunks.
public final class SurfaceCheck {

    // The blocks the checks build with.
    public enum Block {
        AIR("AIR", false, false, true),
        DIRT("DIRT", true, false, true),
        SAND("SAND", true, false, true),
        STONE("STONE", true, false, true),
        LOG("OAK_LOG", true, false, true),
        LEAVES("OAK_LEAVES", false, false, false),
        BARS("IRON_BARS", false, false, true),
        FIRE("FIRE", false, false, false),
        WATER("WATER", false, true, true),
        ICE("ICE", false, false, true);

        final int flags;
        // Solid ground: it occludes, and the ocean floor map stops on it.
        final boolean solid;
        final boolean fluid;
        // Whether the MOTION_BLOCKING_NO_LEAVES height map counts it (fluids do, leaves and air do not).
        final boolean surface;

        Block(String name, boolean solid, boolean fluid, boolean surface) {
            this.flags = BlockStates.classify(name);
            this.solid = solid;
            this.fluid = fluid;
            this.surface = surface && !name.equals("AIR");
        }
    }

    public static final Block DIRT = Block.DIRT;
    public static final Block SAND = Block.SAND;
    public static final Block STONE = Block.STONE;
    public static final Block LOG = Block.LOG;
    public static final Block LEAVES = Block.LEAVES;
    public static final Block BARS = Block.BARS;
    public static final Block FIRE = Block.FIRE;
    public static final Block WATER = Block.WATER;
    public static final Block ICE = Block.ICE;

    private static final int MIN_Y = -64;
    private static final int MAX_Y = 320;
    private static final AtomicInteger NEXT = new AtomicInteger();

    private final Map<Integer, Block> blocks = new HashMap<>();
    private final GameWorld world = GameWorld.virtual("raytrace:surface-check-" + NEXT.incrementAndGet(), MIN_Y, MAX_Y);

    // Fills the column from y0 to y1 (inclusive) with this block.
    public void fill(int y0, int y1, Block block) {
        for (int y = y0; y <= y1; y++) {
            blocks.put(y, block);
        }
    }

    private Block at(int y) {
        return blocks.getOrDefault(y, Block.AIR);
    }

    public int effectiveCeiling(WorldSettings settings) {
        return withTerrain(() -> SurfaceHeights.effectiveCeiling(world, settings, 0, 0));
    }

    public int hardCeiling(WorldSettings settings) {
        return withTerrain(() -> SurfaceHeights.hardCeiling(world, settings, 0, 0));
    }

    private int withTerrain(java.util.function.IntSupplier read) {
        SurfaceHeights.useTestTerrain(world, new SurfaceHeights.TestChunk() {
            @Override
            public int surface(int x, int z) {
                for (int y = MAX_Y - 1; y >= MIN_Y; y--) {
                    if (at(y).surface) {
                        return y;
                    }
                }
                return MIN_Y - 1;
            }

            @Override
            public int flags(int x, int y, int z) {
                return at(y).flags;
            }

            @Override
            public boolean solid(int x, int y, int z) {
                return at(y).solid;
            }

            @Override
            public boolean fluid(int x, int y, int z) {
                return at(y).fluid;
            }

            @Override
            public boolean countsAsSurface(int x, int y, int z) {
                return at(y).surface;
            }
        });
        try {
            return read.getAsInt();
        } finally {
            SurfaceHeights.useTestTerrain(world, null);
        }
    }

    // The id of the made-up world.
    UUID id() {
        return world.getUID();
    }
}
