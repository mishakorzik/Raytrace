package com.heonezen.raytrace.util;

// A read-only identity map from objects to a byte of flags: built once, then read from any thread without a lock, boxing or
// allocation. Used for the server's block states, which are singletons.
public final class IdentityFlags {

    // Returned for a key that is not in the map.
    public static final int MISSING = -1;

    private final Object[] keys;
    private final byte[] values;
    private final int mask;
    private final int size;

    private IdentityFlags(Object[] keys, byte[] values, int size) {
        this.keys = keys;
        this.values = values;
        this.mask = keys.length - 1;
        this.size = size;
    }

    private static int slot(Object key, int mask) {
        int h = System.identityHashCode(key) * 0x9E3779B9;
        return (h ^ (h >>> 16)) & mask;
    }

    // The flags of a key (0 - 255), or MISSING.
    public int get(Object key) {
        Object[] k = keys;
        int index = slot(key, mask);
        while (true) {
            Object found = k[index];
            if (found == key) {
                return values[index] & 0xFF;
            }
            if (found == null) {
                return MISSING;
            }
            index = (index + 1) & mask;
        }
    }

    public int size() {
        return size;
    }

    // Collects entries; build() makes the map. Not thread-safe (one thread builds).
    public static final class Builder {
        private Object[] keys = new Object[1024];
        private byte[] values = new byte[1024];
        private int size;

        public Builder put(Object key, int flags) {
            if (key == null) {
                throw new NullPointerException("key");
            }
            if ((size + 1) * 2 > keys.length) {
                grow();
            }
            int mask = keys.length - 1;
            int index = slot(key, mask);
            while (keys[index] != null) {
                if (keys[index] == key) {
                    values[index] = (byte) flags;
                    return this;
                }
                index = (index + 1) & mask;
            }
            keys[index] = key;
            values[index] = (byte) flags;
            size++;
            return this;
        }

        private void grow() {
            Object[] oldKeys = keys;
            byte[] oldValues = values;
            keys = new Object[oldKeys.length * 2];
            values = new byte[oldKeys.length * 2];
            int mask = keys.length - 1;
            for (int i = 0; i < oldKeys.length; i++) {
                Object key = oldKeys[i];
                if (key != null) {
                    int index = slot(key, mask);
                    while (keys[index] != null) {
                        index = (index + 1) & mask;
                    }
                    keys[index] = key;
                    values[index] = oldValues[i];
                }
            }
        }

        public IdentityFlags build() {
            return new IdentityFlags(keys.clone(), values.clone(), size);
        }
    }
}
