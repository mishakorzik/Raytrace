package com.heonezen.raytrace.util;

import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class IntObjectMap<V> {

    private int[] keys;
    private Object[] values;
    private int size;
    private int mask;

    public IntObjectMap(int expected) {
        int capacity = 16;
        while (capacity < expected * 2) {
            capacity <<= 1;
        }
        allocate(capacity);
    }

    private void allocate(int capacity) {
        keys = new int[capacity];
        values = new Object[capacity];
        mask = capacity - 1;
        size = 0;
    }

    private static int slot(int key, int mask) {
        int h = key * 0x9E3779B9;
        return (h ^ (h >>> 16)) & mask;
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    @SuppressWarnings("unchecked")
    public V get(int key) {
        int index = slot(key, mask);
        Object value;
        while ((value = values[index]) != null) {
            if (keys[index] == key) {
                return (V) value;
            }
            index = (index + 1) & mask;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public V put(int key, V value) {
        if (value == null) {
            throw new NullPointerException("value");
        }
        int index = slot(key, mask);
        Object current;
        while ((current = values[index]) != null) {
            if (keys[index] == key) {
                values[index] = value;
                return (V) current;
            }
            index = (index + 1) & mask;
        }
        keys[index] = key;
        values[index] = value;
        if (++size * 2 > values.length) {
            grow();
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public V remove(int key) {
        int index = slot(key, mask);
        Object current;
        while ((current = values[index]) != null) {
            if (keys[index] == key) {
                deleteAt(index);
                return (V) current;
            }
            index = (index + 1) & mask;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public int removeIf(Predicate<? super V> filter) {
        int removed = 0;
        int index = 0;
        while (index < values.length) {
            Object value = values[index];
            if (value != null && filter.test((V) value)) {
                deleteAt(index);
                removed++;
            } else {
                index++;
            }
        }
        return removed;
    }

    // Hands every value to the action; the action must not add or remove entries.
    @SuppressWarnings("unchecked")
    public void forEachValue(Consumer<? super V> action) {
        Object[] current = values;
        for (Object value : current) {
            if (value != null) {
                action.accept((V) value);
            }
        }
    }

    public void clear() {
        if (size == 0) {
            return;
        }
        if (values.length > 4096) {
            allocate(16);
            return;
        }
        Arrays.fill(values, null);
        size = 0;
    }

    private void deleteAt(int hole) {
        size--;
        int index = hole;
        while (true) {
            index = (index + 1) & mask;
            Object value = values[index];
            if (value == null) {
                break;
            }
            int ideal = slot(keys[index], mask);
            if (((index - ideal) & mask) >= ((index - hole) & mask)) {
                keys[hole] = keys[index];
                values[hole] = value;
                hole = index;
            }
        }
        values[hole] = null;
    }

    private void grow() {
        int[] oldKeys = keys;
        Object[] oldValues = values;
        allocate(oldValues.length << 1);
        for (int i = 0; i < oldValues.length; i++) {
            Object value = oldValues[i];
            if (value != null) {
                int index = slot(oldKeys[i], mask);
                while (values[index] != null) {
                    index = (index + 1) & mask;
                }
                keys[index] = oldKeys[i];
                values[index] = value;
                size++;
            }
        }
    }
}
