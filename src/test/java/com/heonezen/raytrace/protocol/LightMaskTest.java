package com.heonezen.raytrace.protocol;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class LightMaskTest {

    // Shaped like the game's light data: masks, one byte[] per section, and the empty masks.
    static final class FakeLight {
        private final BitSet skyYMask;
        private final BitSet blockYMask;
        private final BitSet emptySkyYMask;
        private final BitSet emptyBlockYMask;
        private final List<byte[]> skyUpdates;
        private final List<byte[]> blockUpdates;

        FakeLight(BitSet skyYMask, BitSet blockYMask, List<byte[]> skyUpdates, List<byte[]> blockUpdates) {
            this.skyYMask = skyYMask;
            this.blockYMask = blockYMask;
            this.emptySkyYMask = new BitSet();
            this.emptyBlockYMask = new BitSet();
            this.skyUpdates = skyUpdates;
            this.blockUpdates = blockUpdates;
        }
    }

    // Shaped like the game's light update: it carries its light data.
    static final class FakeLightPacket {
        private final FakeLight lightData;

        FakeLightPacket(FakeLight lightData) {
            this.lightData = lightData;
        }
    }

    @Test
    void aLightUpdateCarriesNoLightOnlyWhenBothLayersSendNoData() {
        BitSet one = new BitSet();
        one.set(2);
        FakeLight dark = new FakeLight(new BitSet(), new BitSet(), new ArrayList<>(), new ArrayList<>());
        FakeLight sky = new FakeLight(one, new BitSet(), new ArrayList<>(List.of(fullLayer())), new ArrayList<>());
        FakeLight block = new FakeLight(new BitSet(), one, new ArrayList<>(), new ArrayList<>(List.of(fullLayer())));
        assertEquals(true, NativeProtocol.carriesNoLight(new FakeLightPacket(dark)));
        assertEquals(false, NativeProtocol.carriesNoLight(new FakeLightPacket(sky)));
        assertEquals(false, NativeProtocol.carriesNoLight(new FakeLightPacket(block)));
        // Something that is no light update is never taken for a dark one.
        assertEquals(false, NativeProtocol.carriesNoLight(new Object()));
    }
    private static byte[] fullLayer() {
        byte[] layer = new byte[2048];
        Arrays.fill(layer, (byte) 0xFF);
        return layer;
    }

    private static int lightAt(byte[] layer, int x, int y, int z) {
        int index = (y << 8) | (z << 4) | x;
        int value = layer[index >> 1] & 0xFF;
        return (index & 1) == 0 ? value & 0x0F : value >> 4;
    }

    @Test
    void clearLightZeroesOnlyThatBlocksNibble() {
        byte[] layer = fullLayer();
        NativeProtocol.clearLight(layer, 3, 5, 7);
        assertEquals(0, lightAt(layer, 3, 5, 7));
        assertEquals(15, lightAt(layer, 4, 5, 7));
        assertEquals(15, lightAt(layer, 3, 5, 8));
        assertEquals(15, lightAt(layer, 3, 6, 7));
    }

    @Test
    void clearLayerZeroesFakeBlocksAndKeepsEarnedOnes() {
        BitSet mask = new BitSet();
        // Light bit 0 is the section below the world, bit 1 the world's lowest block section.
        mask.set(0);
        mask.set(1);
        List<byte[]> updates = new ArrayList<>(List.of(fullLayer(), fullLayer()));
        FakeLight light = new FakeLight(mask, new BitSet(), updates, new ArrayList<>());
        int[] ceilings = new int[256];
        Arrays.fill(ceilings, 16); // the whole lowest block section is fake
        NativeProtocol.BlockVisibility earned = (x, y, z) -> x == 2 && z == 3 && y == 4;
        NativeProtocol.clearLayer(light, "skyYMask", "skyUpdates", 0, 0, 0, ceilings, earned);
        byte[] lowest = updates.get(1);
        assertEquals(0, lightAt(lowest, 1, 4, 3), "a fake block's light is cleared");
        assertEquals(15, lightAt(lowest, 2, 4, 3), "an earned block keeps its light");
        assertEquals(0, lightAt(lowest, 2, 5, 3), "the rest of the section is cleared");
        assertEquals(15, lightAt(updates.get(0), 1, 4, 3), "the section below the world is left alone");
    }

    @Test
    void clearLayerLeavesLightAtAndAboveTheCeiling() {
        BitSet mask = new BitSet();
        mask.set(1);
        mask.set(2);
        List<byte[]> updates = new ArrayList<>(List.of(fullLayer(), fullLayer()));
        FakeLight light = new FakeLight(mask, new BitSet(), updates, new ArrayList<>());
        int[] ceilings = new int[256];
        Arrays.fill(ceilings, -56); // the world starts at -64: its lowest 8 blocks are fake
        NativeProtocol.clearLayer(light, "skyYMask", "skyUpdates", 0, 0, -64, ceilings, null);
        assertEquals(0, lightAt(updates.get(0), 0, 7, 0), "the block below the ceiling is cleared");
        assertEquals(15, lightAt(updates.get(0), 0, 8, 0), "the block at the ceiling keeps its light");
        assertEquals(15, lightAt(updates.get(1), 0, 0, 0), "the next section lies above the ceiling");
    }

    @Test
    void lightLayersAreIndexedByBlockSection() {
        BitSet mask = new BitSet();
        mask.set(0); // below the world
        mask.set(1); // block section 0
        mask.set(3); // block section 2
        mask.set(5); // above a world of four sections
        byte[] below = fullLayer();
        byte[] lowest = fullLayer();
        byte[] third = fullLayer();
        byte[] above = fullLayer();
        FakeLight light = new FakeLight(mask, new BitSet(), new ArrayList<>(List.of(below, lowest, third, above)), new ArrayList<>());
        byte[][] layers = NativeProtocol.lightLayers(light, "skyYMask", "skyUpdates", 4);
        assertEquals(4, layers.length);
        assertSame(lowest, layers[0]);
        assertNull(layers[1]);
        assertSame(third, layers[2]);
        assertNull(layers[3]);
    }

    @Test
    void copyLightOwnsItsArraysAndLeavesTheOriginalAlone() {
        BitSet mask = new BitSet();
        mask.set(0);
        List<byte[]> updates = new ArrayList<>();
        updates.add(fullLayer());
        FakeLight original = new FakeLight(mask, new BitSet(), updates, new ArrayList<>());
        Object copy = NativeProtocol.copyLight(original, 0, 0);
        assertNotNull(copy);
        assertNotSame(original, copy);
        List<?> copied = (List<?>) NativeProtocol.get(copy, "skyUpdates");
        assertNotSame(updates, copied);
        assertNotSame(updates.get(0), copied.get(0));
        byte[] copiedLayer = (byte[]) copied.get(0);
        NativeProtocol.clearLight(copiedLayer, 1, 2, 3);
        assertEquals(0, lightAt(copiedLayer, 1, 2, 3));
        assertEquals(15, lightAt(updates.get(0), 1, 2, 3), "the shared original keeps its light");
    }

    @Test
    void aLightWithoutUpdatesIsCopiedAsItIs() {
        FakeLight original = new FakeLight(new BitSet(), new BitSet(), new ArrayList<>(), new ArrayList<>());
        Object copy = NativeProtocol.copyLight(original, 0, 0);
        assertNotNull(copy);
        assertEquals(0, ((List<?>) NativeProtocol.get(copy, "skyUpdates")).size());
    }
}
