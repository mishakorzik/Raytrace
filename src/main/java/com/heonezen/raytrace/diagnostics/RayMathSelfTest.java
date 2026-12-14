package com.heonezen.raytrace.diagnostics;

import com.heonezen.raytrace.config.LayerBand;
import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.config.WorldSettings;
import com.heonezen.raytrace.config.YamlSection;
import com.heonezen.raytrace.engine.RaytraceEngine;
import com.heonezen.raytrace.engine.SurfaceCheck;
import com.heonezen.raytrace.platform.BlockStates;
import com.heonezen.raytrace.util.BlockRay;
import com.heonezen.raytrace.util.EntityKind;
import com.heonezen.raytrace.util.EntityKinds;
import com.heonezen.raytrace.util.Mappings;
import com.heonezen.raytrace.util.NmsBlockReader;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

// Self-checks for the ray, surface and chunk-masking code; runs at start-up or stand-alone.
public final class RayMathSelfTest {

    // solid[x][z * 256 + y] - a 16x16x256 chunk of blocks.
    private static final boolean[][] SOLID = new boolean[16][16 * 256];

    private final List<Result> results = new ArrayList<>();

    private RayMathSelfTest() {}

    // One check's outcome.
    public record Result(String name, boolean passed, String detail) {}

    // Runs every check and returns the outcomes, in order.
    public static List<Result> run() {
        RayMathSelfTest test = new RayMathSelfTest();
        test.testTraversal();
        test.testRayPattern();
        test.testSurfaceCeiling();
        test.testSensitiveBlocks();
        test.testShapeBoxes();
        test.testEntityKinds();
        test.testMasking();
        return List.copyOf(test.results);
    }

    // Every entity an ESP shows must land in a hideable category (each class tried under its known names).
    private void testEntityKinds() {
        section("entity categories");
        String entity = "net.minecraft.world.entity.";
        kind("experience orb", EntityKind.ITEM, entity + "ExperienceOrb");
        kind("dropped item", EntityKind.ITEM, entity + "item.ItemEntity");
        kind("arrow", EntityKind.PROJECTILE, entity + "projectile.arrow.Arrow", entity + "projectile.Arrow");
        kind("trident", EntityKind.PROJECTILE, entity + "projectile.arrow.ThrownTrident", entity + "projectile.ThrownTrident");
        kind("fishing hook", EntityKind.PROJECTILE, entity + "projectile.FishingHook");
        kind("fireball", EntityKind.PROJECTILE, entity + "projectile.hurtingprojectile.LargeFireball", entity + "projectile.LargeFireball");
        kind("firework", EntityKind.PROJECTILE, entity + "projectile.FireworkRocketEntity");
        kind("falling block", EntityKind.MISC, entity + "item.FallingBlockEntity");
        kind("primed TNT", EntityKind.MISC, entity + "item.PrimedTnt");
        kind("end crystal", EntityKind.MISC, entity + "boss.enderdragon.EndCrystal");
        kind("eye of ender", EntityKind.MISC, entity + "projectile.EyeOfEnder");
        kind("armor stand", EntityKind.DECOR, entity + "decoration.ArmorStand");
        kind("zombie", EntityKind.MOB, entity + "monster.zombie.Zombie", entity + "monster.Zombie");
        kind("lightning", EntityKind.OTHER, entity + "LightningBolt");
    }

    private void kind(String name, EntityKind expected, String... classNames) {
        for (String className : classNames) {
            Class<?> type;
            try {
                type = Mappings.forName(className, false, RayMathSelfTest.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError missing) {
                continue;
            }
            EntityKind actual = EntityKinds.of(type);
            results.add(new Result("a " + name + " is classified as " + expected, actual == expected, actual == expected ? "" : String.valueOf(actual)));
            return;
        }
        // A class missing under every known name is a failure too, not a skipped check.
        results.add(new Result("a " + name + " is classified as " + expected, false, "the class was not found under any known name"));
    }

    // The segment/box test that decides sight through stairs, slabs and fences.
    private void testShapeBoxes() {
        section("partial block shapes");
        double[] bottomSlab = {0.0, 0.0, 0.0, 1.0, 0.5, 1.0};
        check("a line over a bottom slab passes", hits(bottomSlab, 5.0, 64.75, 10.5, 15.0, 64.75, 10.5), 0);
        check("a line through a bottom slab is blocked", hits(bottomSlab, 5.0, 64.25, 10.5, 15.0, 64.25, 10.5), 1);
        check("a line straight down onto a bottom slab is blocked", hits(bottomSlab, 10.5, 70.0, 10.5, 10.5, 60.0, 10.5), 1);
        check("a line ending before the slab passes", hits(bottomSlab, 5.0, 64.25, 10.5, 9.5, 64.25, 10.5), 0);
        check("a line starting inside the slab is blocked", hits(bottomSlab, 10.5, 64.25, 10.5, 20.0, 64.25, 10.5), 1);
        check("a diagonal line above the slab passes", hits(bottomSlab, 5.0, 66.0, 5.0, 15.0, 65.0, 15.0), 0);
        // A stair: bottom half plus the back quarter on top.
        double[] stair = {0.0, 0.0, 0.0, 1.0, 0.5, 1.0, 0.0, 0.5, 0.5, 1.0, 1.0, 1.0};
        check("a line through the stair notch passes", hits(stair, 5.0, 64.75, 10.25, 15.0, 64.75, 10.25), 0);
        check("a line through the stair step is blocked", hits(stair, 5.0, 64.75, 10.75, 15.0, 64.75, 10.75), 1);
        // Glass panes and bars are drawn see-through, so they hide nothing; doors and trapdoors are drawn solid.
        check("a glass pane is see-through", BlockStates.isSeeThroughName("GLASS_PANE") ? 1 : 0, 1);
        check("a stained glass pane is see-through", BlockStates.isSeeThroughName("LIME_STAINED_GLASS_PANE") ? 1 : 0, 1);
        check("iron bars are see-through", BlockStates.isSeeThroughName("IRON_BARS") ? 1 : 0, 1);
        check("a door is not see-through", BlockStates.isSeeThroughName("OAK_DOOR") ? 0 : 1, 1);
        check("a trapdoor is not see-through", BlockStates.isSeeThroughName("IRON_TRAPDOOR") ? 0 : 1, 1);
        if (BlockStates.ready()) {
            Object pane = BlockStates.defaultState("glass_pane");
            check("the server's glass pane is see-through", pane != null && BlockStates.has(pane, BlockStates.SEE_THROUGH) ? 1 : 0, 1);
            Object door = BlockStates.defaultState("oak_door");
            check("the server's door is not see-through", door != null && !BlockStates.has(door, BlockStates.SEE_THROUGH) ? 1 : 0, 1);
        }
    }

    private static int hits(double[] boxes, double sx, double sy, double sz, double tx, double ty, double tz) {
        return NmsBlockReader.segmentHitsBoxes(boxes, 10, 64, 10, sx, sy, sz, tx, ty, tz) ? 1 : 0;
    }

    // Verifies that the configured fake blocks resolve through the server's own registry.
    private void testMasking() {
        section("chunk masking");
        if (!BlockStates.ready()) {
            // Stand-alone run without a server: there is no block registry to ask.
            return;
        }
        try {
            testMaskingInternal();
        } catch (Throwable throwable) {
            results.add(new Result("the chunk masking could not be run on this server", false, String.valueOf(throwable)));
        }
    }

    private void testMaskingInternal() {
        // The fake blocks resolve through the server itself; they must be distinct blocks.
        Object stoneState = BlockStates.defaultState("minecraft:stone");
        Object deepslateState = BlockStates.defaultState("minecraft:deepslate");
        Object netherrackState = BlockStates.defaultState("minecraft:netherrack");
        Object endStoneState = BlockStates.defaultState("minecraft:end_stone");
        check("the fake stone resolves to a block of its own", stoneState != null ? 1 : 0, 1);
        check("the fake deepslate resolves to a block of its own", deepslateState != null ? 1 : 0, 1);
        check("the fake netherrack resolves to a block of its own", netherrackState != null ? 1 : 0, 1);
        check("the fake end stone resolves to a block of its own", endStoneState != null ? 1 : 0, 1);
        if (stoneState == null || deepslateState == null) {
            return;
        }
        // Every fake block must resolve to a real block, and the deepslate band must not come out as air.
        Object airState = BlockStates.defaultState("minecraft:air");
        check("the fake stone is not air", !stoneState.equals(airState) ? 1 : 0, 1);
        check("the fake deepslate is not air", !deepslateState.equals(airState) ? 1 : 0, 1);
        check("the fake netherrack is not air", netherrackState != null && !netherrackState.equals(airState) ? 1 : 0, 1);
        check("the fake end stone is not air", endStoneState != null && !endStoneState.equals(airState) ? 1 : 0, 1);
        check("the fake stone and the fake deepslate are different blocks", !stoneState.equals(deepslateState) ? 1 : 0, 1);
        check("air is recognised as air", NmsBlockReader.isAirState(airState) ? 1 : 0, 1);
        check("a diamond ore block state is sensitive", NmsBlockReader.isSensitiveBlockState(BlockStates.defaultState("minecraft:deepslate_diamond_ore")) ? 1 : 0, 1);
        check("a stone block state is not sensitive", NmsBlockReader.isSensitiveBlockState(stoneState) ? 0 : 1, 1);
    }

    // Checks that trees, mountains, soil and oceans resolve to the expected masking ceilings.
    private void testSurfaceCeiling() {
        section("surface ceiling");

        WorldSettings settings = new WorldSettings(true, List.of(new LayerBand(64, "minecraft:stone"), new LayerBand(0, "minecraft:deepslate")), true, true, 8);

        // Dirt ground at Y=64 with a tree up to Y=80: the surface must be the ground, not the canopy.
        SurfaceCheck forest = new SurfaceCheck();
        forest.fill(60, 64, SurfaceCheck.DIRT);
        forest.fill(65, 80, SurfaceCheck.LEAVES);
        int forestCeiling = forest.effectiveCeiling(settings);
        check("a forest resolves its surface to the ground, not to the tree canopy", forestCeiling == 57 ? 1 : 0, 1);
        check("the tree canopy itself is never masked", forestCeiling <= 64 ? 1 : 0, 1);
        // The soil buffer never raises the hard cutoff: ores in the buffer stay hidden.
        check("a forest keeps a hard cutoff at the ground", forest.hardCeiling(settings) == 64 ? 1 : 0, 1);

        // A tree trunk on dirt: the log is vegetation, the ground below it is the surface.
        SurfaceCheck trunk = new SurfaceCheck();
        trunk.fill(60, 64, SurfaceCheck.DIRT);
        trunk.fill(65, 70, SurfaceCheck.LOG);
        check("a tree trunk resolves its surface to the ground", trunk.hardCeiling(settings) == 64 ? 1 : 0, 1);

        // A cage of bars on a pillar with a fire in it (the End's guarded crystals): what is inside is in plain view, so the pillar top,
        // under the fire the height map does not count, is the surface.
        SurfaceCheck cage = new SurfaceCheck();
        cage.fill(60, 90, SurfaceCheck.STONE);
        cage.fill(91, 91, SurfaceCheck.FIRE);
        cage.fill(95, 95, SurfaceCheck.BARS);
        check("a cage of bars resolves its surface to the ground inside it", cage.hardCeiling(new WorldSettings(true, List.of(new LayerBand(128, "minecraft:end_stone")), true, true, 2)) == 90 ? 1 : 0, 1);

        // Bare stone mountain in range: stone is no soil, so no real band is kept on top.
        WorldSettings deep = new WorldSettings(true, List.of(new LayerBand(128, "minecraft:stone"), new LayerBand(0, "minecraft:deepslate")), true, true, 8);
        SurfaceCheck stone = new SurfaceCheck();
        stone.fill(64, 120, SurfaceCheck.STONE);
        check("a bare stone mountain is masked from its own surface down", stone.effectiveCeiling(deep) == 120 ? 1 : 0, 1);
        check("a bare stone mountain has the same hard cutoff", stone.hardCeiling(deep) == 120 ? 1 : 0, 1);

        // The same mountain, but with soil on top: the buffer keeps that soil layer real.
        SurfaceCheck soil = new SurfaceCheck();
        soil.fill(64, 112, SurfaceCheck.STONE);
        soil.fill(113, 120, SurfaceCheck.DIRT);
        check("a soil-covered mountain keeps its topsoil layer real", soil.effectiveCeiling(deep) == 113 ? 1 : 0, 1);
        check("the soil buffer does not raise the hard cutoff", soil.hardCeiling(deep) == 120 ? 1 : 0, 1);

        // The configured below-y always wins over the surface.
        check("the configured below-y caps the ceiling", stone.effectiveCeiling(settings) == 64 ? 1 : 0, 1);
        check("the configured below-y also caps the hard cutoff", stone.hardCeiling(settings) == 64 ? 1 : 0, 1);

        // A negative buffer disables surface awareness for both cutoffs.
        WorldSettings flat = new WorldSettings(true, List.of(new LayerBand(128, "minecraft:stone"), new LayerBand(0, "minecraft:deepslate")), true, true, -1);
        check("a negative surface buffer uses the flat hard cutoff", stone.hardCeiling(flat) == 128 ? 1 : 0, 1);

        // An ocean: the surface is the seabed, the water above it is not masked.
        SurfaceCheck ocean = new SurfaceCheck();
        ocean.fill(30, 40, SurfaceCheck.STONE);
        ocean.fill(41, 45, SurfaceCheck.SAND);
        ocean.fill(46, 62, SurfaceCheck.WATER);
        check("an ocean resolves its surface to the seabed, not to the water surface", ocean.effectiveCeiling(settings) == 38 ? 1 : 0, 1);
        check("an ocean keeps a hard cutoff at the seabed", ocean.hardCeiling(settings) == 45 ? 1 : 0, 1);

        // A frozen lake: ice on top of water, sand below; the ice cap is no seabed.
        SurfaceCheck frozen = new SurfaceCheck();
        frozen.fill(40, 50, SurfaceCheck.SAND);
        frozen.fill(51, 61, SurfaceCheck.WATER);
        frozen.fill(62, 62, SurfaceCheck.ICE);
        check("a frozen lake resolves its surface to the lake bed", frozen.hardCeiling(settings) == 50 ? 1 : 0, 1);

        // The deepslate band must be reachable: the fake block below Y=0 is deepslate.
        check("Y -1 is faked as deepslate", "minecraft:deepslate".equals(settings.fakeBlockFor(-1)) ? 1 : 0, 1);
        check("Y 0 is faked as stone", "minecraft:stone".equals(settings.fakeBlockFor(0)) ? 1 : 0, 1);
    }

    // The block classes that must stay hidden even inside the visual soil buffer.
    private void testSensitiveBlocks() {
        section("block sensitivity");
        check("an ore is sensitive", NmsBlockReader.isSensitiveMaterial("IRON_ORE") ? 1 : 0, 1);
        check("a deepslate ore is sensitive", NmsBlockReader.isSensitiveMaterial("DEEPSLATE_DIAMOND_ORE") ? 1 : 0, 1);
        check("a chest is sensitive", NmsBlockReader.isSensitiveMaterial("CHEST") ? 1 : 0, 1);
        check("a spawner is sensitive", NmsBlockReader.isSensitiveMaterial("SPAWNER") ? 1 : 0, 1);
        check("a shulker box is sensitive", NmsBlockReader.isSensitiveMaterial("PURPLE_SHULKER_BOX") ? 1 : 0, 1);
        check("dirt is not sensitive", NmsBlockReader.isSensitiveMaterial("DIRT") ? 0 : 1, 1);
        check("a log is not sensitive", NmsBlockReader.isSensitiveMaterial("OAK_LOG") ? 0 : 1, 1);
    }

    private void testTraversal() {
        section("traversal");
        BlockRay.Solids solids = solids();

        clearGrid();
        check("open air along +X", countOccluding(solids, 0.5, 64.5, 0.5, 10.5, 64.5, 0.5, 4), 0);

        clearGrid();
        fill(5, 5, 0, 15, 0, 255);
        check("one block thick wall along +X", countOccluding(solids, 0.5, 64.5, 0.5, 10.5, 64.5, 0.5, 4), 1);

        fill(4, 4, 0, 15, 0, 255);
        check("two walls along +X", countOccluding(solids, 0.5, 64.5, 0.5, 10.5, 64.5, 0.5, 4), 2);

        clearGrid();
        for (int i = 0; i < 16; i++) {
            SOLID[i][i * 256 + 64] = true;
        }
        check("diagonal wall is detected", countOccluding(solids, 0.5, 64.5, 0.5, 15.5, 64.5, 15.5, 8) > 0 ? 1 : 0, 1);
        check("a ray clear of the diagonal wall sees nothing", countOccluding(solids, 0.5, 64.5, 3.5, 11.5, 64.5, 14.5, 8), 0);

        clearGrid();
        SOLID[0][64] = true;
        check("the block the eye is in is not counted", countOccluding(solids, 0.5, 64.5, 0.5, 4.5, 64.5, 0.5, 4), 0);

        clearGrid();
        fill(2, 2, 0, 15, 0, 255);
        fill(4, 4, 0, 15, 0, 255);
        check("the walk stops as soon as the threshold is reached", countOccluding(solids, 0.5, 64.5, 0.5, 10.5, 64.5, 0.5, 1), 1);

        clearGrid();
        fill(0, 15, 0, 15, 63, 63);
        check("solid ground below", countOccluding(solids, 0.5, 64.5, 0.5, 0.5, 60.5, 0.5, 4), 1);

        clearGrid();
        check("a ray exactly along +Z terminates", countOccluding(solids, 0.5, 64.5, 0.5, 0.5, 64.5, 10.5, 4), 0);
        check("a ray exactly along +X terminates", countOccluding(solids, 0.5, 64.5, 0.5, 10.5, 64.5, 0.5, 4), 0);
        check("a ray exactly along -Y terminates", countOccluding(solids, 0.5, 64.5, 0.5, 0.5, 54.5, 0.5, 4), 0);

        clearGrid();
        fill(5, 5, 4, 4, 64, 64);
        double cornerTargetZ = 0.5 + 10.0 * ((4.5 - 0.05) / 4.5);
        check("a thin block-corner clip is ignored when allowed", BlockRay.countOccluding(solids, 0.5, 64.5, 0.5, 10.5, 64.5, cornerTargetZ, 4, 1), 0);
        check("the same corner clip is solid without the allowance", BlockRay.countOccluding(solids, 0.5, 64.5, 0.5, 10.5, 64.5, cornerTargetZ, 4, 0), 1);

        clearGrid();
        // Wall seam: the eye and the target are diagonal and both side blocks are solid, so the corner stays solid.
        fill(1, 1, 0, 0, 64, 64);
        fill(0, 0, 1, 1, 64, 64);
        check("a wall seam at a block corner is not clipped", BlockRay.countOccluding(solids, 0.5, 64.5, 0.5, 1.5, 64.5, 1.5, 4, 1), 1);

        check("floor(-0.5)", BlockRay.floor(-0.5), -1);
        check("floor(-64.0)", BlockRay.floor(-64.0), -64);
        check("signum(-2)", BlockRay.signum(-2.0), -1);
        check("signum(0)", BlockRay.signum(0.0), 0);
    }

    private static int countOccluding(BlockRay.Solids solids, double ex, double ey, double ez, double tx, double ty, double tz, int stopAfter) {
        return BlockRay.countOccluding(solids, ex, ey, ez, tx, ty, tz, stopAfter, 0);
    }

    // The SOLID grid as one 16x16 chunk repeated in every direction, from Y 0 to 256.
    private static BlockRay.Solids solids() {
        return new BlockRay.Solids() {
            @Override
            public int minY() {
                return 0;
            }

            @Override
            public int maxY() {
                return 256;
            }

            @Override
            public boolean occludes(int x, int y, int z) {
                return y >= 0 && y < 256 && SOLID[x & 15][(z & 15) * 256 + y];
            }
        };
    }

    private void testRayPattern() {
        section("ray pattern");

        // A minimal but complete configuration, so the check prints no config warnings.
        YamlSection configuration = YamlSection.of(Map.of("worlds", Map.of("world", Map.of("enabled", true, "layers", List.of(Map.of("below-y", 64, "block", "STONE"))))));
        RaytraceEngine engine = new RaytraceEngine(new RaytraceConfig(configuration));
        float[] xs;
        float[] ys;
        float[] zs;
        int count;
        try {
            Method rayPlan = RaytraceEngine.class.getDeclaredMethod("rayPlan", int.class, int.class);
            rayPlan.setAccessible(true);
            Object plan = rayPlan.invoke(engine, 7, 176);

            Method countMethod = plan.getClass().getDeclaredMethod("count");
            Method xsMethod = plan.getClass().getDeclaredMethod("xs");
            Method ysMethod = plan.getClass().getDeclaredMethod("ys");
            Method zsMethod = plan.getClass().getDeclaredMethod("zs");
            countMethod.setAccessible(true);
            xsMethod.setAccessible(true);
            ysMethod.setAccessible(true);
            zsMethod.setAccessible(true);
            count = (int) countMethod.invoke(plan);
            xs = (float[]) xsMethod.invoke(plan);
            ys = (float[]) ysMethod.invoke(plan);
            zs = (float[]) zsMethod.invoke(plan);
        } catch (ReflectiveOperationException exception) {
            results.add(new Result("the ray plan could not be inspected", false, String.valueOf(exception)));
            return;
        }
        check("the plan has rays", count > 100 ? 1 : 0, 1);

        boolean allUnit = true;
        for (int i = 0; i < count; i++) {
            double length = Math.sqrt(xs[i] * xs[i] + ys[i] * ys[i] + zs[i] * zs[i]);
            if (Math.abs(length - 1.0) > 1.0e-5) {
                allUnit = false;
                break;
            }
        }
        check("every ray is a unit vector", allUnit ? 1 : 0, 1);

        // the pattern must contain a horizontal ray pointing exactly at yaw 0 (+Z)
        int centre = -1;
        double bestFlatness = Double.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            double yaw = Math.toDegrees(Math.atan2(-xs[i], zs[i]));
            if (Math.abs(yaw) > 1.0e-6) {
                continue;
            }
            if (Math.abs(ys[i]) < bestFlatness) {
                bestFlatness = Math.abs(ys[i]);
                centre = i;
            }
        }
        check("the pattern contains a horizontal ray pointing exactly at yaw 0", centre >= 0 ? 1 : 0, 1);
        if (centre >= 0) {
            check("that ray points along +Z", Math.abs(xs[centre]) < 1.0e-6 && zs[centre] > 0.99 ? 1 : 0, 1);
        }

        // rotating onto a yaw must shift every ray by exactly that yaw
        for (double playerYaw : new double[]{0.0, 37.5, 90.0, 180.0, -122.0}) {
            double radians = Math.toRadians(playerYaw);
            double cos = Math.cos(radians);
            double sin = Math.sin(radians);
            double worst = 0;
            for (int i = 0; i < count; i++) {
                double rx = xs[i] * cos - zs[i] * sin;
                double rz = zs[i] * cos + xs[i] * sin;
                double before = Math.toDegrees(Math.atan2(-xs[i], zs[i]));
                double after = Math.toDegrees(Math.atan2(-rx, rz));
                double delta = Math.abs(((after - before - playerYaw) % 360.0 + 540.0) % 360.0 - 180.0);
                worst = Math.max(worst, delta);
            }
            check("rotating by " + playerYaw + " degrees shifts every ray by the same yaw", worst < 1.0e-3 ? 1 : 0, 1);
        }

        // rotating onto a pitch must shift every ray by exactly that pitch
        double pitch = Math.toRadians(45.0);
        double cos = Math.cos(pitch);
        double sin = Math.sin(pitch);
        double worst = 0;
        for (int i = 0; i < count; i++) {
            double py = ys[i] * cos - zs[i] * sin;
            double pz = zs[i] * cos + ys[i] * sin;
            double before = Math.toDegrees(Math.atan2(-ys[i], zs[i]));
            double after = Math.toDegrees(Math.atan2(-py, pz));
            double delta = Math.abs(((after - before - 45.0) % 360.0 + 540.0) % 360.0 - 180.0);
            worst = Math.max(worst, delta);
        }
        check("rotating by 45 degrees of pitch shifts every ray by the same pitch", worst < 1.0e-3 ? 1 : 0, 1);
    }

    private void section(String name) {
        results.add(new Result("[" + name + "]", true, ""));
    }

    private void check(String name, int actual, int expected) {
        boolean ok = actual == expected;
        results.add(new Result(name, ok, ok ? "" : actual + " (expected " + expected + ")"));
    }

    private static void clearGrid() {
        for (int x = 0; x < 16; x++) {
            Arrays.fill(SOLID[x], false);
        }
    }

    private static void fill(int x0, int x1, int z0, int z1, int y0, int y1) {
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                for (int y = y0; y <= y1; y++) {
                    SOLID[x][z * 256 + y] = true;
                }
            }
        }
    }
}
