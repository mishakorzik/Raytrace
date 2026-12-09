package com.heonezen.raytrace.config;

import com.heonezen.raytrace.util.EntityKind;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldSettingsTest {

    private static WorldSettings overworld() {
        // Deliberately out of order: the bands must be sorted top-down.
        return new WorldSettings(true, List.of(new LayerBand(0, "minecraft:deepslate"), new LayerBand(128, "minecraft:stone")), true, true, 4);
    }

    @Test
    void bandsPickTheFakeBlockByHeight() {
        WorldSettings settings = overworld();
        assertEquals(128, settings.maskCeilingY());
        assertEquals("minecraft:stone", settings.fakeBlockFor(127));
        assertEquals("minecraft:stone", settings.fakeBlockFor(0));
        assertEquals("minecraft:deepslate", settings.fakeBlockFor(-1));
        assertEquals("minecraft:deepslate", settings.fakeBlockFor(-64));
    }

    @Test
    void maskedRangeIsBelowTheCeilingAndAboveTheFloor() {
        WorldSettings settings = overworld();
        assertTrue(settings.isMaskedY(-64, -64));
        assertTrue(settings.isMaskedY(127, -64));
        assertFalse(settings.isMaskedY(128, -64));
        assertFalse(settings.isMaskedY(-65, -64));
    }

    @Test
    void eachKindFollowsItsOwnSwitch() {
        WorldSettings settings = new WorldSettings(true, List.of(), false, true, false, true, false, true, false, 4);
        assertFalse(settings.hides(EntityKind.MOB));
        assertTrue(settings.hides(EntityKind.PLAYER));
        assertFalse(settings.hides(EntityKind.VEHICLE));
        assertTrue(settings.hides(EntityKind.DECOR));
        assertFalse(settings.hides(EntityKind.ITEM));
        assertTrue(settings.hides(EntityKind.PROJECTILE));
        assertFalse(settings.hides(EntityKind.MISC));
        assertFalse(settings.hides(EntityKind.OTHER), "OTHER is never hidden");
        assertTrue(settings.hidesAnyEntity());
    }

    @Test
    void aDisabledWorldHidesNothing() {
        WorldSettings settings = new WorldSettings(false, List.of(new LayerBand(64, "minecraft:stone")), true, true, true, true, true, true, true, 4);
        assertFalse(settings.terrainMaskingEnabled());
        assertFalse(settings.hidesAnyEntity());
        for (EntityKind kind : EntityKind.values()) {
            assertFalse(settings.hides(kind), kind.name());
        }
    }

    @Test
    void terrainMaskChangesAreRecognised() {
        WorldSettings settings = overworld();
        assertTrue(settings.sameTerrainMask(overworld()));
        assertTrue(settings.sameTerrainMask(new WorldSettings(true, List.of(new LayerBand(128, "minecraft:stone"), new LayerBand(0, "minecraft:deepslate")), false, false, 4)), "entity switches do not change the terrain");
        assertFalse(settings.sameTerrainMask(new WorldSettings(true, List.of(new LayerBand(128, "minecraft:stone")), true, true, 4)));
        assertFalse(settings.sameTerrainMask(new WorldSettings(true, List.of(new LayerBand(0, "minecraft:deepslate"), new LayerBand(128, "minecraft:stone")), true, true, 2)));
        assertFalse(settings.sameTerrainMask(new WorldSettings(false, List.of(new LayerBand(0, "minecraft:deepslate"), new LayerBand(128, "minecraft:stone")), true, true, 4)));
        assertTrue(new WorldSettings(false, List.of(), true, true, 4).sameTerrainMask(new WorldSettings(true, List.of(), false, false, 8)), "neither masks terrain");
        assertFalse(settings.sameTerrainMask(null));
    }

    @Test
    void noLayersMeansNoTerrainMasking() {
        WorldSettings settings = new WorldSettings(true, List.of(), true, true, 4);
        assertFalse(settings.terrainMaskingEnabled());
        assertTrue(settings.hidesAnyEntity());
    }
}
