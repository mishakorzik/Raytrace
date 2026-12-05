package com.heonezen.raytrace.util;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IntObjectMapTest {

    private static int slot(int key, int mask) {
        int h = key * 0x9E3779B9;
        return (h ^ (h >>> 16)) & mask;
    }

    @Test
    void behavesLikeAMapThroughRandomChanges() {
        IntObjectMap<Long> map = new IntObjectMap<>(4);
        Map<Integer, Long> reference = new HashMap<>();
        Random random = new Random(11);
        for (int i = 0; i < 300_000; i++) {
            int key = random.nextInt(50) == 0 ? (random.nextBoolean() ? Integer.MIN_VALUE : Integer.MAX_VALUE) : random.nextInt(4000) - 2000;
            int action = random.nextInt(10);
            if (action < 5) {
                long value = random.nextLong();
                assertEquals(reference.put(key, value), map.put(key, value));
            } else if (action < 8) {
                assertEquals(reference.remove(key), map.remove(key));
            } else {
                assertEquals(reference.get(key), map.get(key));
            }
            assertEquals(reference.size(), map.size());
        }
        for (Map.Entry<Integer, Long> entry : reference.entrySet()) {
            assertEquals(entry.getValue(), map.get(entry.getKey()));
        }
        int expected = (int) reference.values().stream().filter(value -> (value & 1) == 0).count();
        assertEquals(expected, map.removeIf(value -> (value & 1) == 0));
        reference.values().removeIf(value -> (value & 1) == 0);
        assertEquals(reference.size(), map.size());
        for (int key = -2100; key < 2100; key++) {
            assertEquals(reference.get(key), map.get(key));
        }
        assertEquals(reference.get(Integer.MIN_VALUE), map.get(Integer.MIN_VALUE));
        assertEquals(reference.get(Integer.MAX_VALUE), map.get(Integer.MAX_VALUE));
        map.clear();
        assertTrue(map.isEmpty());
        assertNull(map.get(5));
    }

    @Test
    void removalInsideACollisionChainKeepsTheRestReachable() {
        List<Integer> colliding = new ArrayList<>();
        for (int key = 0; colliding.size() < 6; key++) {
            if (slot(key, 15) == 15) {
                colliding.add(key);
            }
        }
        IntObjectMap<String> map = new IntObjectMap<>(4);
        for (int key : colliding) {
            map.put(key, "v" + key);
        }
        assertEquals("v" + colliding.get(1), map.remove(colliding.get(1)));
        assertEquals("v" + colliding.get(0), map.remove(colliding.get(0)));
        for (int i = 2; i < colliding.size(); i++) {
            assertEquals("v" + colliding.get(i), map.get(colliding.get(i)), "a key after the removed ones was lost");
        }
        assertNull(map.get(colliding.get(0)));
        assertNull(map.get(colliding.get(1)));
        assertEquals(colliding.size() - 2, map.size());
    }

    @Test
    void removeIfMatchesAPlainMapRoundAfterRound() {
        Random random = new Random(3);
        for (int round = 0; round < 500; round++) {
            IntObjectMap<Integer> map = new IntObjectMap<>(random.nextInt(64));
            Map<Integer, Integer> reference = new HashMap<>();
            int count = random.nextInt(200);
            for (int i = 0; i < count; i++) {
                int key = random.nextInt();
                int value = random.nextInt(10);
                map.put(key, value);
                reference.put(key, value);
            }
            int threshold = random.nextInt(10);
            int removed = map.removeIf(value -> value < threshold);
            int expected = (int) reference.values().stream().filter(value -> value < threshold).count();
            reference.values().removeIf(value -> value < threshold);
            assertEquals(expected, removed);
            assertEquals(reference.size(), map.size());
            for (Map.Entry<Integer, Integer> entry : reference.entrySet()) {
                assertEquals(entry.getValue(), map.get(entry.getKey()));
            }
        }
    }

    @Test
    void nullValuesAreRejected() {
        IntObjectMap<String> map = new IntObjectMap<>(4);
        assertThrows(NullPointerException.class, () -> map.put(1, null));
    }
}
