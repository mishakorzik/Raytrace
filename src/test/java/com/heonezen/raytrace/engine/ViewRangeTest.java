package com.heonezen.raytrace.engine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// The view range is sideways, as the client draws whole chunk columns: a ray down a deep shaft runs to the bottom.
class ViewRangeTest {

    @Test
    void aLevelRayRunsTheViewDistance() {
        assertEquals(80, RaytraceEngine.viewRayLength(1.0, 0.0, 80));
        assertEquals(80, RaytraceEngine.viewRayLength(0.6, 0.8, 80));
    }

    @Test
    void aSteepRayRunsFurtherTheSteeperItIs() {
        // 45 degrees down: 80 blocks sideways are 113 blocks along the ray.
        assertEquals(114, RaytraceEngine.viewRayLength(Math.sqrt(0.5), 0.0, 80));
        // Nearly straight down: far beyond the depth of any shaft.
        assertTrue(RaytraceEngine.viewRayLength(0.01, 0.0, 80) >= 4096 - 1);
        // Straight down: only the world's floor ends it.
        assertEquals(4096, RaytraceEngine.viewRayLength(0.0, 0.0, 80));
    }
}