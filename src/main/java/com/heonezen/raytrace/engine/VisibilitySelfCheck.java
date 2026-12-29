package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.config.LayerBand;
import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.config.WorldSettings;
import com.heonezen.raytrace.config.YamlSection;
import com.heonezen.raytrace.platform.GameWorld;
import com.heonezen.raytrace.util.CellPos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

// Startup self-check reproducing issue #2: players becoming invisible to another player after respawn or teleport
// on an open platform at y=96 (below default mask ceiling y=128), plus anti-ESP controls.
public final class VisibilitySelfCheck {

    private static final int PLATFORM_Y = 96;
    private static final int FLOOR_Y = PLATFORM_Y - 1;
    private static final int CAVE_SURFACE_Y = 120;
    private static final int MASK_CEILING_Y = 128;
    private static final int SURFACE_BUFFER = 4;
    private static final double PLAYER_WIDTH = 0.6;
    private static final double PLAYER_HEIGHT = 1.8;
    private static final double EYE_HEIGHT = 1.62;
    private static final String WORLD_NAME = "raytrace-visibility-selfcheck";

    private VisibilitySelfCheck() {}

    public record Result(String name, boolean passed, String detail) {}

    public static List<Result> run(YamlSection grids) {
        YamlSection configuration = YamlSection.of(Map.of("worlds", Map.of(WORLD_NAME, Map.of("enabled", true))));
        if (grids != null) {
            configuration = configuration.with("grids", grids.asMap());
        }
        RaytraceConfig config = new RaytraceConfig(configuration);
        WorldSettings settings = new WorldSettings(true, List.of(new LayerBand(MASK_CEILING_Y, "minecraft:stone")), true, true, SURFACE_BUFFER);
        WorldSettings flatSettings = new WorldSettings(true, List.of(new LayerBand(MASK_CEILING_Y, "minecraft:stone")), true, true, -1);
        int gridSize = config.blockGrid().size();
        int threshold = config.entityGrid().occlusionBlocks();
        int raisedY = PLATFORM_Y + 1;
        long forever = System.nanoTime() + 3_600_000_000_000L;

        double eyeX = 0.5;
        double eyeY = PLATFORM_Y + EYE_HEIGHT;
        double eyeZ = 0.5;
        double targetX = 10.5;
        double targetY = PLATFORM_Y;
        double targetZ = 0.5;
        double nearTargetX = 3.5;

        List<Result> results = new ArrayList<>();

        // 1. Right after respawn/reset with no cached ceiling entry for the chunk (cache miss / invalidated chunk).
        {
            RaytraceEngine engine = new RaytraceEngine(config);
            GameWorld world = GameWorld.virtual(WORLD_NAME, -64, 320);
            SurfaceHeights.useTestTerrain(world, flatPlatform());
            try {
                PlayerState state = resetState(world);
                boolean occluded = engine.isEntityOccluded(state, world, settings, eyeX, eyeY, eyeZ, targetX, targetY, targetZ, PLAYER_WIDTH, PLAYER_HEIGHT, threshold, true);
                results.add(new Result(
                        "open-air player visible after reset (y=96, uncached ceiling)",
                        !occluded,
                        occluded ? "target in open air at y=" + PLATFORM_Y + " is treated as occluded by MaskProbe on a ceiling cache miss" : ""
                ));
            } finally {
                SurfaceHeights.useTestTerrain(world, null);
            }
        }

        // 2. Right after respawn/reset with a single raised block (15, y=97, 15) elsewhere in the same 16x16 chunk.
        {
            RaytraceEngine engine = new RaytraceEngine(config);
            GameWorld world = GameWorld.virtual(WORLD_NAME, -64, 320);
            PlayerState state = resetState(world);
            storePlatformCeilings(engine, world.getUID(), FLOOR_Y, raisedY, forever);
            boolean occluded = engine.isEntityOccluded(state, world, settings, eyeX, eyeY, eyeZ, targetX, targetY, targetZ, PLAYER_WIDTH, PLAYER_HEIGHT, threshold, true);
            results.add(new Result(
                    "open-air player visible after reset (y=96, raised block in chunk)",
                    !occluded,
                    occluded ? "target in open air at y=" + PLATFORM_Y + " is treated as occluded by MaskProbe (raised block elsewhere in chunk)" : ""
            ));
        }

        // 3. Same unearned cell (viewer and target 3 blocks apart) with a raised block elsewhere in the chunk.
        {
            RaytraceEngine engine = new RaytraceEngine(config);
            GameWorld world = GameWorld.virtual(WORLD_NAME, -64, 320);
            PlayerState state = resetState(world);
            storePlatformCeilings(engine, world.getUID(), FLOOR_Y, raisedY, forever);
            boolean occluded = engine.isEntityOccluded(state, world, settings, eyeX, eyeY, eyeZ, nearTargetX, targetY, targetZ, PLAYER_WIDTH, PLAYER_HEIGHT, threshold, true);
            results.add(new Result(
                    "same-cell player visible after reset (y=96, raised block in chunk)",
                    !occluded,
                    occluded ? "nearby target inside the viewer's own unearned cell is treated as occluded by MaskProbe" : ""
            ));
        }

        // 4. Control: completely flat platform chunk must stay visible.
        {
            RaytraceEngine engine = new RaytraceEngine(config);
            GameWorld world = GameWorld.virtual(WORLD_NAME, -64, 320);
            PlayerState state = resetState(world);
            storePlatformCeilings(engine, world.getUID(), FLOOR_Y, FLOOR_Y, forever);
            boolean occluded = engine.isEntityOccluded(state, world, settings, eyeX, eyeY, eyeZ, targetX, targetY, targetZ, PLAYER_WIDTH, PLAYER_HEIGHT, threshold, true);
            results.add(new Result(
                    "open-air player visible after reset (y=96, flat chunk ceiling)",
                    !occluded,
                    occluded ? "target in open air at y=" + PLATFORM_Y + " is occluded even with flat chunk ceiling " + FLOOR_Y : ""
            ));
        }

        // 5. Anti-ESP control: player below column ceiling in unearned terrain must stay hidden.
        {
            RaytraceEngine engine = new RaytraceEngine(config);
            GameWorld world = GameWorld.virtual(WORLD_NAME, -64, 320);
            PlayerState state = resetState(world);
            storePlatformCeilings(engine, world.getUID(), CAVE_SURFACE_Y, CAVE_SURFACE_Y, forever);
            boolean occluded = engine.isEntityOccluded(state, world, settings, eyeX, eyeY, eyeZ, targetX, targetY, targetZ, PLAYER_WIDTH, PLAYER_HEIGHT, threshold, true);
            results.add(new Result(
                    "underground player stays hidden below column ceiling",
                    occluded,
                    occluded ? "" : "target underground at y=" + PLATFORM_Y + " below ceiling y=" + CAVE_SURFACE_Y + " was NOT occluded"
            ));
        }

        // 6. Anti-ESP control: surface-buffer -1 (flat masking) must stay hidden below mask ceiling.
        {
            RaytraceEngine engine = new RaytraceEngine(config);
            GameWorld world = GameWorld.virtual(WORLD_NAME, -64, 320);
            PlayerState state = resetState(world);
            boolean occluded = engine.isEntityOccluded(state, world, flatSettings, eyeX, eyeY, eyeZ, targetX, targetY, targetZ, PLAYER_WIDTH, PLAYER_HEIGHT, threshold, true);
            results.add(new Result(
                    "player stays hidden when surface detection is disabled",
                    occluded,
                    occluded ? "" : "target at y=" + PLATFORM_Y + " below flat ceiling y=" + MASK_CEILING_Y + " was NOT occluded"
            ));
        }

        // 7. Respawn bubble survives ClientboundRespawnPacket reset while old earned cells are cleared.
        {
            GameWorld world = GameWorld.virtual(WORLD_NAME, -64, 320);
            PlayerState state = new PlayerState();
            state.setWorld(world);
            CellPos oldCell = CellPos.of(100, PLATFORM_Y, 100, gridSize);
            CellPos bubbleCell = CellPos.of(0, PLATFORM_Y, 0, gridSize);
            state.markCellVisible(oldCell);
            state.markCellVisible(bubbleCell);
            state.noteRespawnBubble(world.getUID(), gridSize, new long[]{CellPos.pack(bubbleCell.cellX(), bubbleCell.cellY(), bubbleCell.cellZ())});
            state.onClientReset(world);
            boolean bubbleKept = state.isBlockVisible(0, PLATFORM_Y, 0, gridSize);
            boolean oldCleared = !state.isBlockVisible(100, PLATFORM_Y, 100, gridSize);
            results.add(new Result(
                    "respawn bubble survives ClientboundRespawnPacket reset",
                    bubbleKept && oldCleared,
                    !bubbleKept ? "saved respawn bubble was wiped by onClientReset()" : (!oldCleared ? "old earned cell survived onClientReset()" : "")
            ));
        }

        return List.copyOf(results);
    }

    private static SurfaceHeights.TestChunk flatPlatform() {
        return new SurfaceHeights.TestChunk() {
            @Override
            public int surface(int x, int z) {
                return FLOOR_Y;
            }

            @Override
            public int flags(int x, int y, int z) {
                return 0;
            }

            @Override
            public boolean solid(int x, int y, int z) {
                return y <= FLOOR_Y;
            }

            @Override
            public boolean fluid(int x, int y, int z) {
                return false;
            }

            @Override
            public boolean countsAsSurface(int x, int y, int z) {
                return y <= FLOOR_Y;
            }
        };
    }

    private static PlayerState resetState(GameWorld world) {
        PlayerState state = new PlayerState();
        state.setWorld(world);
        state.onClientReset(world);
        state.takeClientReset();
        return state;
    }

    private static void storePlatformCeilings(RaytraceEngine engine, UUID worldId, int floorY, int cornerY, long forever) {
        for (int chunkX = -1; chunkX <= 1; chunkX++) {
            for (int chunkZ = -1; chunkZ <= 1; chunkZ++) {
                int[] ceilings = new int[256];
                int[] oreCeilings = new int[256];
                Arrays.fill(ceilings, floorY);
                Arrays.fill(oreCeilings, floorY);
                int corner = (15 << 4) | 15;
                ceilings[corner] = cornerY;
                oreCeilings[corner] = cornerY;
                int maxHard = Math.max(floorY, cornerY);
                engine.storePointEntry(worldId, chunkX, chunkZ, new RaytraceEngine.CeilingEntry(ceilings, oreCeilings, maxHard, forever, forever));
            }
        }
    }
}
