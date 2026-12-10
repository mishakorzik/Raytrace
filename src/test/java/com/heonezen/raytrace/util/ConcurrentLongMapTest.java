package com.heonezen.raytrace.util;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConcurrentLongMapTest {

    @Test
    void behavesLikeAMapThroughRandomChanges() {
        ConcurrentLongMap<Long> map = new ConcurrentLongMap<>();
        Map<Long, Long> reference = new HashMap<>();
        Random random = new Random(7);
        for (int i = 0; i < 200_000; i++) {
            // A small key range, so keys are removed and come back; the special empty key is in it too.
            long key = random.nextInt(5000) == 0 ? Long.MIN_VALUE : random.nextInt(3000) - 1500L;
            int action = random.nextInt(10);
            if (action < 6) {
                long value = random.nextLong();
                assertEquals(reference.put(key, value), map.put(key, value));
            } else if (action < 9) {
                assertEquals(reference.remove(key), map.remove(key));
            } else {
                assertEquals(reference.get(key), map.get(key));
            }
            assertEquals(reference.size(), map.size());
        }
        for (Map.Entry<Long, Long> entry : reference.entrySet()) {
            assertEquals(entry.getValue(), map.get(entry.getKey()));
        }
        int[] seen = {0};
        map.forEach((key, value) -> {
            assertEquals(reference.get(key), value);
            seen[0]++;
        });
        assertEquals(reference.size(), seen[0]);
        map.removeIf(value -> value % 2 == 0);
        reference.values().removeIf(value -> value % 2 == 0);
        assertEquals(reference.size(), map.size());
        map.clear();
        assertTrue(map.isEmpty());
        assertNull(map.get(5));
    }

    @Test
    void readersNeverSeeAWrongValueWhileAWriterChurns() throws Exception {
        ConcurrentLongMap<Long> map = new ConcurrentLongMap<>();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicBoolean wrong = new AtomicBoolean();
        Thread reader = new Thread(() -> {
            Random random = new Random(3);
            while (!stop.get()) {
                long key = random.nextInt(4000);
                Long value = map.get(key);
                // Every value ever stored under a key is that key times three.
                if (value != null && value != key * 3) {
                    wrong.set(true);
                }
            }
        });
        reader.start();
        Random random = new Random(5);
        for (int i = 0; i < 500_000; i++) {
            long key = random.nextInt(4000);
            if (random.nextBoolean()) {
                map.put(key, key * 3);
            } else {
                map.remove(key);
            }
        }
        stop.set(true);
        reader.join();
        assertFalse(wrong.get(), "a reader saw a value stored under another key");
    }
}
