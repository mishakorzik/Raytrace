package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.TestPlugins;
import com.heonezen.raytrace.config.GridSettings;
import com.heonezen.raytrace.config.LayerBand;
import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.config.WorldSettings;
import com.heonezen.raytrace.util.CellPos;
import com.heonezen.raytrace.util.LongIntMap;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// The real scan code in a made-up cavern: sparse rays leave fake cubes floating in the air, the open-air fill must close them,
// and it must add nothing but air that the eye sees (nothing behind the pillar, no wall cell).
class OpenAirFillTest {

    private static final int SIZE = 4;
    // The cavern: open from x -40 to 40, y 20 to 60, z 0 to 100; a pillar stands in it, and one block hangs in the air.
    private static boolean solid(int x, int y, int z) {
        boolean cavern = x >= -40 && x < 40 && y >= 20 && y < 60 && z >= 0 && z < 100;
        boolean pillar = x >= 8 && x < 16 && z >= 40 && z < 48;
        boolean hanging = x == 21 && y == 50 && z == 31;
        return !cavern || pillar || hanging;
    }

    @Test
    void floatingFakeCubesCloseAndNothingUnseenOpens() {
        TestPlugins plugins = new TestPlugins();
        YamlConfiguration configuration = new YamlConfiguration();
        configuration.set("worlds.cavern.enabled", true);
        configuration.set("grids.blocks.size", SIZE);
        configuration.set("grids.blocks.target-total-rays", 500);
        RaytraceConfig config = new RaytraceConfig(plugins.plugin, configuration);
        RaytraceEngine engine = new RaytraceEngine(plugins.plugin, config);
        World world = world();
        WorldSettings settings = new WorldSettings(true, List.of(new LayerBand(256, Material.NETHERRACK)), true, true, 2);
        long forever = System.nanoTime() + 3_600_000_000_000L;
        for (int cx = -10; cx <= 10; cx++) {
            for (int cz = -10; cz <= 10; cz++) {
                engine.storePointEntry(world.getUID(), cx, cz, new RaytraceEngine.CeilingEntry(new int[256], new int[256], 255, forever, forever));
            }
        }
        GridSettings.BlockGrid grid = config.blockGrid();
        double ex = 0.5;
        double ey = 40.5;
        double ez = 10.5;
        int radius = 128;

        // The sparse ray pattern, as one scan casts it.
        RaytraceEngine.RayContext ctx = context(engine, world, settings, grid);
        LongIntMap touched = new LongIntMap(4096);
        RaytraceEngine.RayPlan plan = engine.rayPlan(SIZE, radius);
        engine.castPattern(ctx, plan, ex, ey, ez, 0.0F, 0.0F, RaytraceEngine.REFINE_OFFSETS[0], 0, plan.count(), radius, touched);
        PlayerState state = new PlayerState();
        touched.forEach((key, depth) -> {
            if (depth <= 1) {
                CellPos cell = new CellPos(CellPos.unpackX(key), CellPos.unpackY(key), CellPos.unpackZ(key), SIZE);
                state.markCellVisible(cell);
                state.offerAirFill(cell);
            }
        });

        // Reference: every cell of pure air whose centre the eye sees, exactly the rule the fill uses.
        RaytraceEngine.RayContext reference = context(engine, world, settings, grid);
        reference.steps = Integer.MAX_VALUE;
        Set<CellPos> seenAir = new HashSet<>();
        for (int x = -40 / SIZE; x < 40 / SIZE; x++) {
            for (int y = 20 / SIZE; y < 60 / SIZE; y++) {
                for (int z = 0; z < 100 / SIZE; z++) {
                    double cx = x * SIZE + SIZE / 2.0;
                    double cy = y * SIZE + SIZE / 2.0;
                    double cz = z * SIZE + SIZE / 2.0;
                    if (reference.isOpenAir(x, y, z) && reference.sees(ex, ey, ez, cx, cy, cz) && (cx - ex) * (cx - ex) + (cy - ey) * (cy - ey) + (cz - ez) * (cz - ez) <= radius * radius) {
                        seenAir.add(new CellPos(x, y, z, SIZE));
                    }
                }
            }
        }
        int before = 0;
        for (CellPos cell : seenAir) {
            if (state.isCellVisible(cell)) {
                before++;
            }
        }

        // The fill, scan after scan, until it has nothing left to look at.
        List<CellPos> filled = new ArrayList<>();
        for (int scan = 0; scan < 1000 && state.hasAirFill(); scan++) {
            RaytraceEngine.RayContext fillCtx = context(engine, world, settings, grid);
            fillCtx.steps = 200_000;
            engine.fillOpenAir(state, fillCtx, ex, ey, ez, radius, 512, filled);
        }
        int after = 0;
        for (CellPos cell : seenAir) {
            if (state.isCellVisible(cell)) {
                after++;
            }
        }

        assertTrue(before < seenAir.size() * 0.9, "the sparse rays alone must leave gaps, or this test proves nothing (" + before + " of " + seenAir.size() + ")");
        assertTrue(after >= seenAir.size() * 0.99, "after the fill only " + after + " of " + seenAir.size() + " air cells in sight are real (rays alone: " + before + ")");
        for (CellPos cell : filled) {
            boolean nextToSeenAir = false;
            for (int[] o : new int[][]{{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}}) {
                nextToSeenAir |= seenAir.contains(new CellPos(cell.cellX() + o[0], cell.cellY() + o[1], cell.cellZ() + o[2], SIZE));
            }
            boolean open = reference.isOpenAir(cell.cellX(), cell.cellY(), cell.cellZ());
            assertTrue(open ? seenAir.contains(cell) || anyPointInPlainSight(reference, ex, ey, ez, cell) : nextToSeenAir || anyPointInPlainSight(reference, ex, ey, ez, cell), cell + " was filled but is neither air in sight nor the first cell of rock next to it");
            // Never a cell the eye has no clear line into (rock behind rock), whatever led the fill there.
            assertTrue(open || anyPointInPlainSight(reference, ex, ey, ez, cell), cell + " has blocks and is out of plain sight, yet it was filled");
        }
        // The cell with the hanging block in it floated as a fake cube; the fill must close it too.
        CellPos hangingCell = CellPos.of(21, 50, 31, SIZE);
        assertTrue(state.isCellVisible(hangingCell), "the cell with the hanging block stayed fake");
        // Rock two cells behind the cavern wall stays fake.
        CellPos deepInWall = CellPos.of(-46, 40, 20, SIZE);
        assertTrue(!state.isCellVisible(deepInWall), "a cell deep in the wall turned real");
        // Wholly in the pillar's shadow, seen from the eye: it must stay fake.
        CellPos behindPillar = CellPos.of(21, 40, 77, SIZE);
        assertTrue(!anyPointInPlainSight(reference, ex, ey, ez, behindPillar), "the test cell must be wholly in the pillar's shadow");
        assertTrue(!state.isCellVisible(behindPillar), "a cell hidden behind the pillar turned real");
        assertEquals(new HashSet<>(filled).size(), filled.size(), "a cell was filled twice");

        // The player flies to the other side of the pillar. The rays pass through cells that are already real; queued again, they let
        // the fill reach what was hidden behind the pillar from the first spot and is in view from the second.
        double fx = 30.5;
        double fy = 40.5;
        double fz = 90.5;
        state.updateEye(fx, fy, fz);
        RaytraceEngine.RayContext second = context(engine, world, settings, grid);
        LongIntMap touchedAgain = new LongIntMap(4096);
        engine.castPattern(second, plan, fx, fy, fz, 180.0F, 0.0F, RaytraceEngine.REFINE_OFFSETS[0], 0, plan.count(), radius, touchedAgain);
        touchedAgain.forEach((key, depth) -> {
            if (depth <= 1) {
                CellPos cell = new CellPos(CellPos.unpackX(key), CellPos.unpackY(key), CellPos.unpackZ(key), SIZE);
                if (!state.isCellVisible(cell)) {
                    state.markCellVisible(cell);
                }
                state.offerAirFill(key, SIZE);
            }
        });
        for (int scan = 0; scan < 1000 && state.hasAirFill(); scan++) {
            RaytraceEngine.RayContext fillCtx = context(engine, world, settings, grid);
            fillCtx.steps = 200_000;
            engine.fillOpenAir(state, fillCtx, fx, fy, fz, radius, 512, new ArrayList<>());
        }
        CellPos nowInView = CellPos.of(12, 40, 70, SIZE);
        RaytraceEngine.RayContext check = context(engine, world, settings, grid);
        check.steps = Integer.MAX_VALUE;
        assertTrue(check.sees(fx, fy, fz, 12 + SIZE / 2.0, 40 + SIZE / 2.0, 70 + SIZE / 2.0), "the test cell must be in view from the second spot");
        assertTrue(state.isCellVisible(nowInView), "a cell that came into view after the move was not filled");
    }

    @Test
    void aCellOutOfSightIsLookedAtAgainOnceTheEyeMoves() {
        TestPlugins plugins = new TestPlugins();
        YamlConfiguration configuration = new YamlConfiguration();
        configuration.set("worlds.cavern.enabled", true);
        configuration.set("grids.blocks.size", SIZE);
        RaytraceConfig config = new RaytraceConfig(plugins.plugin, configuration);
        RaytraceEngine engine = new RaytraceEngine(plugins.plugin, config);
        World world = world();
        WorldSettings settings = new WorldSettings(true, List.of(new LayerBand(256, Material.NETHERRACK)), true, true, 2);
        long forever = System.nanoTime() + 3_600_000_000_000L;
        for (int cx = -10; cx <= 10; cx++) {
            for (int cz = -10; cz <= 10; cz++) {
                engine.storePointEntry(world.getUID(), cx, cz, new RaytraceEngine.CeilingEntry(new int[256], new int[256], 255, forever, forever));
            }
        }
        GridSettings.BlockGrid grid = config.blockGrid();
        int radius = 128;
        // Only the fill, no rays at all: one revealed cell at the eye is where it starts.
        PlayerState state = new PlayerState();
        state.updateEye(0.5, 40.5, 10.5);
        CellPos start = CellPos.of(0, 40, 10, SIZE);
        state.markCellVisible(start);
        state.offerAirFill(start);
        for (int scan = 0; scan < 1000 && state.hasAirFill(); scan++) {
            RaytraceEngine.RayContext fillCtx = context(engine, world, settings, grid);
            fillCtx.steps = 200_000;
            engine.fillOpenAir(state, fillCtx, 0.5, 40.5, 10.5, radius, 512, new ArrayList<>());
        }
        CellPos behindPillar = CellPos.of(21, 40, 77, SIZE);
        assertTrue(!state.isCellVisible(behindPillar), "the cell behind the pillar must be out of sight from the first spot");
        assertTrue(!state.fillRetryDue(), "nothing is due before the eye moves");

        // The eye moves to the other side; no ray passes near the cell, only the remembered retries can reach it.
        state.updateEye(30.5, 40.5, 90.5);
        assertTrue(state.fillRetryDue(), "the cells that failed for sight must be due once the eye moved");
        for (int scan = 0; scan < 1000 && (state.hasAirFill() || state.fillRetryDue()); scan++) {
            if (!state.hasAirFill()) {
                state.takeFillRetries(SIZE);
            }
            RaytraceEngine.RayContext fillCtx = context(engine, world, settings, grid);
            fillCtx.steps = 200_000;
            engine.fillOpenAir(state, fillCtx, 30.5, 40.5, 90.5, radius, 512, new ArrayList<>());
        }
        assertTrue(state.isCellVisible(behindPillar), "a cell that came into view after the move stayed fake");
    }

    @Test
    void aQueueThatNeverEmptiesStillKeepsItsIndexBounded() {
        // A long flight: new cells keep coming, so the queue is never empty and never cleared.
        PlayerState state = new PlayerState();
        state.updateEye(0.0, 0.0, 0.0);
        state.offerAirFill(CellPos.pack(0, 0, 0), SIZE);
        for (int i = 1; i < 400_000; i++) {
            state.offerAirFill(CellPos.pack(i, 0, 0), SIZE);
            state.pollAirFill();
            assertTrue(state.hasAirFill(), "the queue must stay busy for this test");
        }
        assertTrue(state.airFillIndexSize() <= 16_384 * 4 + 1, "the index grew to " + state.airFillIndexSize() + " entries");
    }

    @Test
    void aFullQueueKeepsTheCellsNearestTheEye() {
        PlayerState state = new PlayerState();
        state.updateEye(0.0, 0.0, 0.0);
        // Far cells fill the queue to its limit, then near ones come.
        for (int i = 0; i < 16_384; i++) {
            state.offerAirFill(CellPos.pack(1000 + i, 0, 0), SIZE);
        }
        state.offerAirFill(CellPos.pack(1, 0, 0), SIZE);
        assertEquals(CellPos.pack(1, 0, 0), state.pollAirFill(), "the near cell offered to a full queue was dropped");
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "size {0}")
    @org.junit.jupiter.params.provider.CsvSource({"4, true", "8, true", "9, false", "16, false"})
    void theFillRunsOnlyForCellsUpToEight(int size, boolean expected) {
        TestPlugins plugins = new TestPlugins();
        YamlConfiguration configuration = new YamlConfiguration();
        configuration.set("grids.blocks.size", size);
        RaytraceConfig config = new RaytraceConfig(plugins.plugin, configuration);
        assertEquals(expected, RaytraceEngine.fillsOpenAir(config.blockGrid()));
    }

    @Test
    void theQueueGivesTheNearestCellFirstAndTakesACellOnce() {
        PlayerState state = new PlayerState();
        state.updateEye(0.0, 0.0, 0.0);
        state.offerAirFill(CellPos.pack(10, 0, 0), SIZE);
        state.offerAirFill(CellPos.pack(1, 0, 0), SIZE);
        state.offerAirFill(CellPos.pack(5, 0, 0), SIZE);
        state.offerAirFill(CellPos.pack(1, 0, 0), SIZE);
        assertEquals(CellPos.pack(1, 0, 0), state.pollAirFill());
        assertEquals(CellPos.pack(5, 0, 0), state.pollAirFill());
        // A cell that was taken out can be queued again (from a new spot its neighbours may look different).
        state.offerAirFill(CellPos.pack(1, 0, 0), SIZE);
        assertEquals(CellPos.pack(1, 0, 0), state.pollAirFill());
        assertEquals(CellPos.pack(10, 0, 0), state.pollAirFill());
        assertTrue(!state.hasAirFill(), "a duplicate offer was queued twice");
    }

    // A floor (below y 40) under a ledge (y 40) that covers one floor cell except a single gap in its corner, with a notch in the floor
    // right below the gap. From above the eye sees into the notch only through the gap - none of the fixed points of the face
    // the floor cell shares with the ledge's cell. The fill must still turn that floor cell real; without the gap it must not.
    private static boolean ledge(int x, int y, int z, boolean gap) {
        if (gap && x == 0 && z == 7 && (y == 40 || y == 39)) {
            return false;
        }
        return y < 40 || (y == 40 && x >= 0 && x < 8 && z >= 0 && z < 8);
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "gap {0}")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void aCellSeenOnlyThroughAGapIsFilled(boolean gap) {
        TestPlugins plugins = new TestPlugins();
        YamlConfiguration configuration = new YamlConfiguration();
        configuration.set("worlds.cavern.enabled", true);
        configuration.set("grids.blocks.size", 8);
        RaytraceConfig config = new RaytraceConfig(plugins.plugin, configuration);
        RaytraceEngine engine = new RaytraceEngine(plugins.plugin, config);
        World world = world();
        WorldSettings settings = new WorldSettings(true, List.of(new LayerBand(256, Material.NETHERRACK)), true, true, 2);
        long forever = System.nanoTime() + 3_600_000_000_000L;
        for (int cx = -4; cx <= 4; cx++) {
            for (int cz = -4; cz <= 4; cz++) {
                engine.storePointEntry(world.getUID(), cx, cz, new RaytraceEngine.CeilingEntry(new int[256], new int[256], 255, forever, forever));
            }
        }
        GridSettings.BlockGrid grid = config.blockGrid();
        RaytraceEngine.TestTerrain terrain = (x, y, z) -> ledge(x, y, z, gap);
        double ex = 4.5;
        double ey = 60.5;
        double ez = 4.5;
        PlayerState state = new PlayerState();
        state.updateEye(ex, ey, ez);
        // The ledge's cell is real (a ray hit the ledge); the fill starts from it.
        CellPos ledgeCell = new CellPos(0, 5, 0, 8);
        state.markCellVisible(ledgeCell);
        state.offerAirFill(ledgeCell);
        RaytraceEngine.RayContext look = context(engine, world, settings, grid, terrain);
        assertTrue(gap == look.sees(ex, ey, ez, 0.5, 39.99, 7.5, 0), "the notch must be in view exactly when the gap is there");
        for (int scan = 0; scan < 1000 && state.hasAirFill(); scan++) {
            RaytraceEngine.RayContext fillCtx = context(engine, world, settings, grid, terrain);
            fillCtx.steps = 200_000;
            engine.fillOpenAir(state, fillCtx, ex, ey, ez, 40, 512, new ArrayList<>());
        }
        assertEquals(gap, state.isCellVisible(new CellPos(0, 4, 0, 8)), gap ? "the floor cell seen through the gap stayed fake" : "a floor cell wholly under the ledge turned real");
    }
    // Whether any point of the cell (a 5 x 5 x 5 lattice, its faces a hair inside, and the middle of every block on each face, a hair
    // inside) is on a clear line from the eye.
    private static boolean anyPointInPlainSight(RaytraceEngine.RayContext reference, double ex, double ey, double ez, CellPos cell) {
        for (int axis = 0; axis < 3; axis++) {
            for (int side = 0; side < 2; side++) {
                double plane = side == 0 ? 0.01 : SIZE - 0.01;
                for (int a = 0; a < SIZE; a++) {
                    for (int b = 0; b < SIZE; b++) {
                        double x = cell.minBlockX() + (axis == 0 ? plane : a + 0.5);
                        double y = cell.minBlockY() + (axis == 1 ? plane : (axis == 0 ? a : b) + 0.5);
                        double z = cell.minBlockZ() + (axis == 2 ? plane : b + 0.5);
                        if (reference.sees(ex, ey, ez, x, y, z, 0)) {
                            return true;
                        }
                    }
                }
            }
        }
        for (int i = 0; i <= 4; i++) {
            for (int j = 0; j <= 4; j++) {
                for (int k = 0; k <= 4; k++) {
                    double x = cell.minBlockX() + Math.min(SIZE - 0.01, Math.max(0.01, i * SIZE / 4.0));
                    double y = cell.minBlockY() + Math.min(SIZE - 0.01, Math.max(0.01, j * SIZE / 4.0));
                    double z = cell.minBlockZ() + Math.min(SIZE - 0.01, Math.max(0.01, k * SIZE / 4.0));
                    if (reference.sees(ex, ey, ez, x, y, z, 0)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static RaytraceEngine.RayContext context(RaytraceEngine engine, World world, WorldSettings settings, GridSettings.BlockGrid grid) {
        return context(engine, world, settings, grid, OpenAirFillTest::solid);
    }

    private static RaytraceEngine.RayContext context(RaytraceEngine engine, World world, WorldSettings settings, GridSettings.BlockGrid grid, RaytraceEngine.TestTerrain terrain) {
        RaytraceEngine.RayContext ctx = engine.new RayContext(world, settings, grid, Integer.MAX_VALUE, Long.MAX_VALUE);
        ctx.testTerrain = terrain;
        return ctx;
    }

    private static World world() {
        UUID id = UUID.nameUUIDFromBytes("cavern".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return (World) Proxy.newProxyInstance(OpenAirFillTest.class.getClassLoader(), new Class<?>[]{World.class}, (proxy, method, args) -> switch (method.getName()) {
            case "getMinHeight" -> 0;
            case "getMaxHeight" -> 256;
            case "getUID" -> id;
            case "getName" -> "cavern";
            case "isChunkLoaded" -> true;
            case "hashCode" -> id.hashCode();
            case "equals" -> proxy == args[0];
            case "toString" -> "cavern";
            default -> null;
        });
    }
}
