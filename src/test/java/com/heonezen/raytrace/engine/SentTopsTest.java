package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.TestPlugins;
import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.util.CellPos;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SentTopsTest {

    private static int[] filled(int value) {
        int[] array = new int[256];
        Arrays.fill(array, value);
        return array;
    }

    private static World world(UUID id) {
        return (World) Proxy.newProxyInstance(SentTopsTest.class.getClassLoader(), new Class<?>[]{World.class}, (proxy, method, args) -> switch (method.getName()) {
            case "getUID" -> id;
            case "getName", "toString" -> "tops";
            case "getMinHeight" -> -64;
            case "getMaxHeight" -> 320;
            case "hashCode" -> id.hashCode();
            case "equals" -> proxy == args[0];
            default -> null;
        });
    }

    private static RaytraceEngine engine() {
        TestPlugins plugins = new TestPlugins();
        YamlConfiguration configuration = new YamlConfiguration();
        configuration.set("worlds.tops.enabled", true);
        return new RaytraceEngine(plugins.plugin, new RaytraceConfig(plugins.plugin, configuration));
    }

    @Test
    void keepsTheLowestSoilAndTheHighestHardTopEverSent() {
        int[] soil = filled(60);
        int[] hard = filled(64);
        RaytraceEngine.SentTops tops = RaytraceEngine.SentTops.of(soil, hard);
        assertTrue(tops.covers(soil, hard));
        assertSame(tops, tops.merge(soil, hard), "an identical send must not allocate a new snapshot");
        assertEquals(64, tops.highMax);

        int[] lowerSoil = soil.clone();
        lowerSoil[5] = 50;
        int[] higherHard = hard.clone();
        higherHard[7] = 90;
        assertFalse(tops.covers(lowerSoil, hard));
        assertFalse(tops.covers(soil, higherHard));
        RaytraceEngine.SentTops merged = tops.merge(lowerSoil, higherHard);
        assertEquals(50, merged.lowSoil[5]);
        assertEquals(60, merged.lowSoil[6]);
        assertEquals(90, merged.highHard[7]);
        assertEquals(64, merged.highHard[8]);
        assertEquals(90, merged.highMax);
        assertEquals(60, tops.lowSoil[5], "a snapshot other threads may read was changed");
        assertEquals(64, tops.highHard[7], "a snapshot other threads may read was changed");

        int[] higherSoil = filled(70);
        int[] lowerHard = filled(40);
        assertTrue(merged.covers(higherSoil, lowerHard));
        assertSame(merged, merged.merge(higherSoil, lowerHard));
    }

    @Test
    void theEngineKeepsTopsPerWorldAndChunkUntilTheChunkUnloads() {
        RaytraceEngine engine = engine();
        UUID id = UUID.randomUUID();
        int[] soil = filled(60);
        int[] hard = filled(64);
        engine.noteSentTops(id, 3, -2, soil, hard);
        RaytraceEngine.SentTops first = engine.sentTops(id, 3, -2);
        assertNotNull(first);
        assertNull(engine.sentTops(id, 3, -1));
        assertNull(engine.sentTops(UUID.randomUUID(), 3, -2));
        engine.noteSentTops(id, 3, -2, soil, hard);
        assertSame(first, engine.sentTops(id, 3, -2));
        int[] lowerSoil = soil.clone();
        lowerSoil[9] = 30;
        engine.noteSentTops(id, 3, -2, lowerSoil, hard);
        assertEquals(30, engine.sentTops(id, 3, -2).lowSoil[9]);
        engine.onChunkUnload(world(id), 3, -2);
        assertNull(engine.sentTops(id, 3, -2), "the client dropped the chunk with the server, so nothing about it may be kept");
    }

    @Test
    void unearnedChangesAreMaskedOnlyWhereEveryClientShowsTheFakeBlock() {
        RaytraceEngine engine = engine();
        UUID id = UUID.randomUUID();
        World world = world(id);
        long ceilings = SurfaceHeights.packCeilings(60, 64);
        assertEquals(60, engine.fakeTop(world, 5, 5, ceilings), "without a sent chunk the live soil top decides");

        int[] soil = filled(60);
        soil[(5 << 4) | 5] = 55;
        engine.noteSentTops(id, 0, 0, soil, filled(64));
        assertEquals(55, engine.fakeTop(world, 5, 5, ceilings), "a client that got the chunk with a lower soil top shows real blocks above it");
        assertEquals(60, engine.fakeTop(world, 6, 5, ceilings));

        PlayerState state = new PlayerState();
        assertFalse(engine.masksUnearnedChange(state, world, 5, 64, 5, null, ceilings, false), "at or above the hard top nothing is masked");
        assertTrue(engine.masksUnearnedChange(state, world, 5, 54, 5, null, ceilings, false));
        assertTrue(engine.masksUnearnedChange(state, world, 5, 58, 5, null, ceilings, false), "a valuable change in the soil band stays hidden");

        state.updateEye(5.5, 56.0, 5.5);
        assertTrue(engine.masksUnearnedChange(state, world, 5, 54, 5, null, ceilings, true));
        assertTrue(state.hasHiddenChanges(), "a hidden change next to the viewer must be checked again");
        long[] into = new long[8];
        assertEquals(1, state.takeHiddenChanges(into));
        assertEquals(CellPos.pack(5, 54, 5), into[0]);
        assertTrue(engine.masksUnearnedChange(state, world, 105, 54, 5, null, ceilings, true));
        assertFalse(state.hasHiddenChanges(), "a far change is left to the scans");
    }
}
