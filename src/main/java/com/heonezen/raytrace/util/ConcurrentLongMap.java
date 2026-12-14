package com.heonezen.raytrace.util;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.function.Predicate;

// A long -> object map for any number of readers and few writers: reads take no lock and allocate nothing (no boxed key, no
// node), writes are serialised. Open addressing; a removed entry leaves its key behind with no value until the next rebuild, so a
// reader racing a writer only ever sees a missing or a whole value. Every slot is published with release stores and read with
// acquire loads, so a reader that finds a key also sees the value written before it, fully constructed, on every CPU.
public final class ConcurrentLongMap<V> {

    // A key and value visitor.
    @FunctionalInterface
    public interface Visitor<V> {
        void visit(long key, V value);
    }

    // The key no slot can hold: it marks an empty slot. A real entry under it lives in its own field.
    private static final long EMPTY = Long.MIN_VALUE;

    private static final VarHandle KEYS = MethodHandles.arrayElementVarHandle(long[].class);
    private static final VarHandle VALUES = MethodHandles.arrayElementVarHandle(Object[].class);

    private static final class Table {
        final long[] keys;
        final Object[] values;
        final int mask;

        Table(int capacity) {
            keys = new long[capacity];
            java.util.Arrays.fill(keys, EMPTY);
            values = new Object[capacity];
            mask = capacity - 1;
        }
    }

    private volatile Table table = new Table(16);
    private volatile Object emptyKeyValue;
    private volatile int size;
    // Slots holding a key, live or removed (writers only).
    private int occupied;

    private static int slot(long key, int mask) {
        long h = key * 0x9E3779B97F4A7C15L;
        return (int) (h ^ (h >>> 32)) & mask;
    }

    @SuppressWarnings("unchecked")
    public V get(long key) {
        if (key == EMPTY) {
            return (V) emptyKeyValue;
        }
        Table t = table;
        long[] keys = t.keys;
        int mask = t.mask;
        int index = slot(key, mask);
        while (true) {
            long found = (long) KEYS.getAcquire(keys, index);
            if (found == key) {
                return (V) VALUES.getAcquire(t.values, index);
            }
            if (found == EMPTY) {
                return null;
            }
            index = (index + 1) & mask;
        }
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    // Stores a value (null is not a value: use remove); returns the previous one.
    @SuppressWarnings("unchecked")
    public synchronized V put(long key, V value) {
        if (value == null) {
            throw new NullPointerException("value");
        }
        if (key == EMPTY) {
            Object previous = emptyKeyValue;
            emptyKeyValue = value;
            if (previous == null) {
                size++;
            }
            return (V) previous;
        }
        Table t = table;
        int index = slot(key, t.mask);
        while (true) {
            long found = t.keys[index];
            if (found == key) {
                Object previous = t.values[index];
                VALUES.setRelease(t.values, index, value);
                if (previous == null) {
                    size++;
                }
                return (V) previous;
            }
            if (found == EMPTY) {
                break;
            }
            index = (index + 1) & t.mask;
        }
        if ((occupied + 1) * 2 > t.keys.length) {
            rebuild();
            put(key, value);
            return null;
        }
        // The value first: a reader that sees the key then finds either nothing yet or the whole value.
        VALUES.setRelease(t.values, index, value);
        KEYS.setRelease(t.keys, index, key);
        occupied++;
        size++;
        return null;
    }

    @SuppressWarnings("unchecked")
    public synchronized V remove(long key) {
        if (key == EMPTY) {
            Object previous = emptyKeyValue;
            if (previous != null) {
                emptyKeyValue = null;
                size--;
            }
            return (V) previous;
        }
        Table t = table;
        int index = slot(key, t.mask);
        while (true) {
            long found = t.keys[index];
            if (found == key) {
                Object previous = t.values[index];
                if (previous != null) {
                    VALUES.setRelease(t.values, index, null);
                    size--;
                }
                return (V) previous;
            }
            if (found == EMPTY) {
                return null;
            }
            index = (index + 1) & t.mask;
        }
    }

    public synchronized void clear() {
        table = new Table(16);
        emptyKeyValue = null;
        size = 0;
        occupied = 0;
    }

    // Removes every entry whose value matches.
    @SuppressWarnings("unchecked")
    public synchronized int removeIf(Predicate<? super V> filter) {
        int removed = 0;
        Object special = emptyKeyValue;
        if (special != null && filter.test((V) special)) {
            emptyKeyValue = null;
            size--;
            removed++;
        }
        Table t = table;
        for (int i = 0; i < t.keys.length; i++) {
            Object value = t.values[i];
            if (value != null && filter.test((V) value)) {
                VALUES.setRelease(t.values, i, null);
                size--;
                removed++;
            }
        }
        return removed;
    }

    // Visits a snapshot-ish view of the entries (entries changed meanwhile may or may not be seen).
    @SuppressWarnings("unchecked")
    public void forEach(Visitor<? super V> visitor) {
        Object special = emptyKeyValue;
        if (special != null) {
            visitor.visit(EMPTY, (V) special);
        }
        Table t = table;
        for (int i = 0; i < t.keys.length; i++) {
            long key = (long) KEYS.getAcquire(t.keys, i);
            if (key == EMPTY) {
                continue;
            }
            Object value = VALUES.getAcquire(t.values, i);
            if (value != null) {
                visitor.visit(key, (V) value);
            }
        }
    }

    // A new table that holds only the live entries, twice as big when they fill more than a quarter of it.
    private void rebuild() {
        Table old = table;
        int live = size - (emptyKeyValue != null ? 1 : 0);
        int capacity = old.keys.length;
        while (live * 4 >= capacity) {
            capacity <<= 1;
        }
        while (capacity > 16 && live * 16 < capacity) {
            capacity >>= 1;
        }
        Table fresh = new Table(capacity);
        int count = 0;
        for (int i = 0; i < old.keys.length; i++) {
            Object value = old.values[i];
            if (value != null && old.keys[i] != EMPTY) {
                int index = slot(old.keys[i], fresh.mask);
                while (fresh.keys[index] != EMPTY) {
                    index = (index + 1) & fresh.mask;
                }
                fresh.values[index] = value;
                fresh.keys[index] = old.keys[i];
                count++;
            }
        }
        occupied = count;
        // The volatile write publishes the whole new table to readers.
        table = fresh;
    }
}
