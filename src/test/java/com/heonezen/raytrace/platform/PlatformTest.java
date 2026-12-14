package com.heonezen.raytrace.platform;

import com.heonezen.raytrace.util.IdentityFlags;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlatformTest {

    private static boolean has(String name, int flag) {
        return (BlockStates.classify(name) & flag) != 0;
    }

    @Test
    void blockNamesAreClassifiedLikeThePluginsMaterials() {
        assertTrue(has("DIAMOND_ORE", BlockStates.SENSITIVE));
        assertTrue(has("DEEPSLATE_DIAMOND_ORE", BlockStates.SENSITIVE));
        assertTrue(has("NETHER_GOLD_ORE", BlockStates.SENSITIVE));
        assertTrue(has("ANCIENT_DEBRIS", BlockStates.SENSITIVE));
        assertTrue(has("CHEST", BlockStates.SENSITIVE));
        assertTrue(has("LIGHT_BLUE_SHULKER_BOX", BlockStates.SENSITIVE));
        assertTrue(has("SHULKER_BOX", BlockStates.SENSITIVE));
        assertTrue(has("TRIAL_SPAWNER", BlockStates.SENSITIVE));
        assertEquals(0, BlockStates.classify("STONE"));
        assertTrue(has("GRASS_BLOCK", BlockStates.SOFT_SURFACE));
        assertTrue(has("SAND", BlockStates.SOFT_SURFACE));
        assertTrue(has("OAK_LOG", BlockStates.VEGETATION));
        assertTrue(has("CRIMSON_STEM", BlockStates.VEGETATION));
        assertTrue(has("WARPED_HYPHAE", BlockStates.VEGETATION));
        assertTrue(has("AZALEA_LEAVES", BlockStates.VEGETATION));
        assertTrue(has("CAVE_AIR", BlockStates.AIR));
        assertTrue(has("WATER", BlockStates.FLUID));
        assertTrue(!has("DIRT", BlockStates.SENSITIVE));
    }

    @Test
    void panesAndBarsAreSeeThroughButDoorsAreNot() {
        assertTrue(has("GLASS_PANE", BlockStates.SEE_THROUGH));
        assertTrue(has("RED_STAINED_GLASS_PANE", BlockStates.SEE_THROUGH));
        assertTrue(has("IRON_BARS", BlockStates.SEE_THROUGH));
        assertTrue(has("WAXED_OXIDIZED_COPPER_BARS", BlockStates.SEE_THROUGH));
        assertTrue(!has("OAK_DOOR", BlockStates.SEE_THROUGH));
        assertTrue(!has("IRON_TRAPDOOR", BlockStates.SEE_THROUGH));
        // A full glass block never blocked a sight line: it does not occlude, so it needs no flag.
        assertTrue(!has("GLASS", BlockStates.SEE_THROUGH));
        assertTrue(!has("STONE", BlockStates.SEE_THROUGH));
    }

    @Test
    void registryIdsBecomeMaterialNames() {
        assertEquals("DEEPSLATE_DIAMOND_ORE", BlockStates.materialName("minecraft:deepslate_diamond_ore"));
        assertEquals("ZINC_ORE", BlockStates.materialName("create:zinc_ore"));
        assertTrue(has(BlockStates.materialName("create:zinc_ore"), BlockStates.SENSITIVE), "modded ores are hidden too");
    }

    @Test
    void worldsAnswerToTheirDimensionIdAndThePaperName() {
        assertArrayEquals(new String[]{"minecraft:overworld", "world", "overworld"}, GameWorld.configNames("minecraft:overworld"));
        assertArrayEquals(new String[]{"minecraft:the_nether", "world_nether", "the_nether"}, GameWorld.configNames("minecraft:the_nether"));
        assertArrayEquals(new String[]{"minecraft:the_end", "world_the_end", "the_end"}, GameWorld.configNames("minecraft:the_end"));
        assertArrayEquals(new String[]{"mymod:mining"}, GameWorld.configNames("mymod:mining"));
        GameWorld world = GameWorld.virtual("minecraft:overworld", -64, 320);
        assertEquals(-64, world.getMinHeight());
        assertEquals(320, world.getMaxHeight());
        assertEquals(world.getUID(), GameWorld.virtual("minecraft:overworld", 0, 256).getUID(), "the id follows the dimension");
        assertNotEquals(world.getUID(), GameWorld.virtual("minecraft:the_nether", 0, 256).getUID());
        assertEquals(null, world.chunkAt(0, 0), "a made-up world has no loaded chunks");
    }

    @Test
    void identityFlagsFindEveryKeyByIdentity() {
        IdentityFlags.Builder builder = new IdentityFlags.Builder();
        List<Object> keys = new ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            Object key = new Object();
            keys.add(key);
            builder.put(key, i & 0xFF);
        }
        IdentityFlags flags = builder.build();
        assertEquals(5000, flags.size());
        for (int i = 0; i < keys.size(); i++) {
            assertEquals(i & 0xFF, flags.get(keys.get(i)));
        }
        assertEquals(IdentityFlags.MISSING, flags.get(new Object()));
        // Equal but not the same: identity decides.
        IdentityFlags strings = new IdentityFlags.Builder().put(new String("a"), 1).build();
        assertEquals(IdentityFlags.MISSING, strings.get(new String("a")));
    }

    @Test
    void delayedTasksRunInOrderWhenDue() {
        Tasks.clear();
        List<String> ran = new ArrayList<>();
        Tasks.runLater(() -> ran.add("second"), 2);
        Tasks.runLater(() -> ran.add("first"), 1);
        Tasks.runLater(() -> ran.add("third"), 2);
        Tasks.tick();
        assertEquals(List.of("first"), ran);
        Tasks.tick();
        assertEquals(List.of("first", "second", "third"), ran);
        Tasks.tick();
        assertEquals(3, ran.size());
    }
}
