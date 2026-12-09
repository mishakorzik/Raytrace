package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.TestPlugins;
import com.heonezen.raytrace.config.RaytraceConfig;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RayPlanTest {

    private static RaytraceEngine engine(int targetRays) {
        TestPlugins plugins = new TestPlugins();
        YamlConfiguration configuration = new YamlConfiguration();
        configuration.set("worlds.world.enabled", true);
        configuration.set("grids.blocks.target-total-rays", targetRays);
        return new RaytraceEngine(plugins.plugin, new RaytraceConfig(plugins.plugin, configuration));
    }

    @ParameterizedTest(name = "grid {0}, radius {1}, {2} rays")
    @CsvSource({"8, 176, 2600", "8, 176, 1000", "4, 272, 6000", "16, 64, 500", "1, 512, 10000"})
    void patternIsUnitLengthCoversAllDirectionsAndHitsItsBudget(int grid, int radius, int target) {
        RaytraceEngine.RayPlan plan = engine(target).rayPlan(grid, radius);
        int count = plan.count();
        // Fewer rays than the budget is fine when the view needs fewer; more than ~25% over is not.
        assertTrue(count >= 100 && count <= target * 1.25, "count " + count + " for target " + target);
        boolean ahead = false;
        boolean behind = false;
        boolean up = false;
        boolean down = false;
        for (int i = 0; i < count; i++) {
            double x = plan.xs()[i];
            double y = plan.ys()[i];
            double z = plan.zs()[i];
            assertEquals(1.0, Math.sqrt(x * x + y * y + z * z), 1.0e-5, "ray " + i + " is not a unit vector");
            ahead |= z > 0.9999 && Math.abs(x) < 1.0e-4;
            behind |= z < -0.9999 && Math.abs(x) < 1.0e-4;
            up |= y > 0.99;
            down |= y < -0.99;
        }
        assertTrue(ahead, "a ray points exactly ahead");
        assertTrue(behind, "a ray points exactly behind");
        assertTrue(up && down, "the pattern reaches up and down");
        assertTrue(plan.yawStep() > 0 && plan.pitchStep() > 0);
    }

    @ParameterizedTest(name = "grid {0}, {1} rays")
    @CsvSource({"4, 5250", "8, 2800"})
    void anySixthOfThePatternLooksEveryWay(int grid, int target) {
        RaytraceEngine.RayPlan plan = engine(target).rayPlan(grid, 160);
        // The front part comes first: every ray in it is inside the cone a moving player's scans sweep first, and it is about the
        // share of all directions that the cone covers.
        double limit = Math.cos(Math.toRadians(RaytraceEngine.FRONT_CONE_DEGREES));
        int front = plan.frontCount();
        for (int i = 0; i < front; i++) {
            assertTrue(plan.zs()[i] >= limit - 1.0e-6, "ray " + i + " of the front part points outside the cone");
        }
        for (int i = front; i < plan.count(); i++) {
            assertTrue(plan.zs()[i] < limit, "ray " + i + " is in the cone but not in the front part");
        }
        assertTrue(front > plan.count() / 20 && front < plan.count() / 3, "front part of " + front + " rays out of " + plan.count());
        // The rest: a scan cut short casts a run of it, which must cover all directions coarsely.
        int rest = plan.count() - front;
        int run = rest / 6;
        for (int start = front; start + run <= plan.count(); start += run) {
            boolean[] quadrant = new boolean[4];
            boolean up = false;
            boolean down = false;
            for (int index = start; index < start + run; index++) {
                double x = plan.xs()[index];
                double z = plan.zs()[index];
                if (Math.abs(plan.ys()[index]) < 0.9) {
                    quadrant[(x >= 0 ? 1 : 0) + (z >= 0 ? 2 : 0)] = true;
                }
                up |= plan.ys()[index] > 0.5;
                down |= plan.ys()[index] < -0.5;
            }
            assertTrue(quadrant[0] && quadrant[1] && quadrant[2] && quadrant[3] && up && down, "rays " + start + "-" + (start + run) + " leave a direction out");
        }
    }

    @ParameterizedTest(name = "radius {0}")
    @CsvSource({"64", "176", "512"})
    void sameSettingsReuseTheCachedPlan(int radius) {
        RaytraceEngine engine = engine(2600);
        assertTrue(engine.rayPlan(8, radius) == engine.rayPlan(8, radius));
    }
}
