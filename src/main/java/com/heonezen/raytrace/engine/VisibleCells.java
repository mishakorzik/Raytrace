package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.util.CellPos;
import com.heonezen.raytrace.util.ConcurrentLongMap;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLongArray;

// The cells a player has earned, as one bit per cell, grouped by the chunk column of the cell's minimum corner. Any thread may ask
// (the chunk mask runs on Netty threads) without a lock or an allocation; changes are serialised.
final class VisibleCells {

    // Minecraft's widest world: used until the world's own height is known.
    private static final int DEFAULT_MIN_Y = -2048;
    private static final int DEFAULT_MAX_Y = 2048;

    // One chunk column: x and z of the cells whose minimum corner lies in it, y over the world's height.
    static final class Column {
        final int size;
        final int firstCellX;
        final int firstCellZ;
        final int width;
        final int baseCellY;
        final int rows;
        final AtomicLongArray bits;
        // Cells set (changed under the owner's lock).
        volatile int count;

        Column(int size, int chunkX, int chunkZ, int minY, int maxY) {
            this.size = size;
            this.firstCellX = -Math.floorDiv(-chunkX * 16, size);
            this.firstCellZ = -Math.floorDiv(-chunkZ * 16, size);
            this.width = (16 + size - 1) / size;
            this.baseCellY = Math.floorDiv(minY, size);
            this.rows = Math.floorDiv(maxY - 1, size) - baseCellY + 1;
            this.bits = new AtomicLongArray((rows * width * width + 63) >>> 6);
        }

        // The bit of a cell, or -1 when the cell is outside this column's range.
        int index(int cellX, int cellY, int cellZ) {
            int lx = cellX - firstCellX;
            int lz = cellZ - firstCellZ;
            int ly = cellY - baseCellY;
            if (lx < 0 || lx >= width || lz < 0 || lz >= width || ly < 0 || ly >= rows) {
                return -1;
            }
            return (ly * width + lx) * width + lz;
        }

        boolean has(int index) {
            return (bits.get(index >>> 6) & (1L << index)) != 0;
        }

        // Clears a bit; false if it was not set (writer only).
        boolean clear(int index) {
            int word = index >>> 6;
            long mask = 1L << index;
            while (true) {
                long current = bits.get(word);
                if ((current & mask) == 0) {
                    return false;
                }
                if (bits.compareAndSet(word, current, current & ~mask)) {
                    return true;
                }
            }
        }

        // Sets a bit; false if it was set already (writer only).
        boolean set(int index) {
            int word = index >>> 6;
            long mask = 1L << index;
            while (true) {
                long current = bits.get(word);
                if ((current & mask) != 0) {
                    return false;
                }
                if (bits.compareAndSet(word, current, current | mask)) {
                    return true;
                }
            }
        }
    }

    private final ConcurrentLongMap<Column> columns = new ConcurrentLongMap<>();
    private volatile int size;
    private volatile int minY = DEFAULT_MIN_Y;
    private volatile int maxY = DEFAULT_MAX_Y;
    // Keys of columns to drop, reused between calls (writer only).
    private long[] dropBuffer = new long[64];
    // How many keys of dropBuffer are in use (writer only).
    private int dropCount;

    static long columnKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xffffffffL);
    }

    // The height of the world the cells belong to; new columns cover exactly this range.
    synchronized void setHeightRange(int minY, int maxY) {
        if (maxY > minY) {
            this.minY = minY;
            this.maxY = maxY;
        }
    }

    int size() {
        return size;
    }

    boolean isEmpty() {
        return size == 0;
    }

    boolean contains(CellPos cell) {
        return contains(cell.cellX(), cell.cellY(), cell.cellZ(), cell.size());
    }

    boolean contains(int cellX, int cellY, int cellZ, int cellSize) {
        Column column = columns.get(columnKey(Math.floorDiv(cellX * cellSize, 16), Math.floorDiv(cellZ * cellSize, 16)));
        if (column == null || column.size != cellSize) {
            return false;
        }
        int index = column.index(cellX, cellY, cellZ);
        return index >= 0 && column.has(index);
    }

    // Whether any cell has its minimum corner in this chunk column.
    boolean hasColumn(int chunkX, int chunkZ) {
        Column column = columns.get(columnKey(chunkX, chunkZ));
        return column != null && column.count > 0;
    }

    // Adds a cell; false if it was there already. A cell outside the world's height is not kept (it stays fake, which is safe).
    synchronized boolean add(CellPos cell) {
        int cellSize = cell.size();
        int chunkX = Math.floorDiv(cell.minBlockX(), 16);
        int chunkZ = Math.floorDiv(cell.minBlockZ(), 16);
        long key = columnKey(chunkX, chunkZ);
        Column column = columns.get(key);
        if (column == null || column.size != cellSize) {
            if (column != null) {
                size -= column.count;
            }
            column = new Column(cellSize, chunkX, chunkZ, minY, maxY);
            columns.put(key, column);
        }
        int index = column.index(cell.cellX(), cell.cellY(), cell.cellZ());
        if (index < 0 || !column.set(index)) {
            return false;
        }
        column.count++;
        size++;
        return true;
    }

    // Forgets one cell; false if it was not there.
    synchronized boolean remove(int cellX, int cellY, int cellZ, int cellSize) {
        Column column = columns.get(columnKey(Math.floorDiv(cellX * cellSize, 16), Math.floorDiv(cellZ * cellSize, 16)));
        if (column == null || column.size != cellSize) {
            return false;
        }
        int index = column.index(cellX, cellY, cellZ);
        if (index < 0 || !column.clear(index)) {
            return false;
        }
        column.count--;
        size--;
        return true;
    }

    synchronized int fillColumn(int chunkX, int chunkZ, int cellSize) {
        long key = columnKey(chunkX, chunkZ);
        Column column = new Column(cellSize, chunkX, chunkZ, minY, maxY);
        int countX = Math.floorDiv(chunkX * 16 + 15, cellSize) - column.firstCellX + 1;
        int countZ = Math.floorDiv(chunkZ * 16 + 15, cellSize) - column.firstCellZ + 1;
        int total;
        if (countX == column.width && countZ == column.width) {
            total = column.rows * column.width * column.width;
            int words = total >>> 6;
            for (int word = 0; word < words; word++) {
                column.bits.set(word, -1L);
            }
            if ((total & 63) != 0) {
                column.bits.set(words, (1L << (total & 63)) - 1L);
            }
        } else {
            total = 0;
            for (int ly = 0; ly < column.rows; ly++) {
                for (int lx = 0; lx < countX; lx++) {
                    for (int lz = 0; lz < countZ; lz++) {
                        column.set((ly * column.width + lx) * column.width + lz);
                        total++;
                    }
                }
            }
        }
        column.count = total;
        Column previous = columns.put(key, column);
        int added = total - (previous == null ? 0 : previous.count);
        size += added;
        return added;
    }

    // Forgets one chunk column; returns how many cells it held.
    synchronized int forgetColumn(int chunkX, int chunkZ) {
        Column removed = columns.remove(columnKey(chunkX, chunkZ));
        if (removed == null) {
            return 0;
        }
        size -= removed.count;
        return removed.count;
    }

    // Forgets every column outside the square radius; returns how many cells they held.
    synchronized int forgetOutside(int centerChunkX, int centerChunkZ, int radiusChunks) {
        dropCount = 0;
        columns.forEach((key, column) -> {
            int columnX = (int) (key >> 32);
            int columnZ = (int) key;
            if (Math.abs(columnX - centerChunkX) > radiusChunks || Math.abs(columnZ - centerChunkZ) > radiusChunks) {
                if (dropCount == dropBuffer.length) {
                    dropBuffer = java.util.Arrays.copyOf(dropBuffer, dropCount * 2);
                }
                dropBuffer[dropCount++] = key;
            }
        });
        int forgotten = 0;
        for (int i = 0; i < dropCount; i++) {
            Column removed = columns.remove(dropBuffer[i]);
            if (removed != null) {
                forgotten += removed.count;
            }
        }
        size -= forgotten;
        return forgotten;
    }

    // Every cell, as objects (config reload only).
    synchronized Set<CellPos> snapshot() {
        Set<CellPos> result = new HashSet<>();
        columns.forEach((key, column) -> {
            for (int ly = 0; ly < column.rows; ly++) {
                for (int lx = 0; lx < column.width; lx++) {
                    for (int lz = 0; lz < column.width; lz++) {
                        if (column.has((ly * column.width + lx) * column.width + lz)) {
                            result.add(new CellPos(column.firstCellX + lx, column.baseCellY + ly, column.firstCellZ + lz, column.size));
                        }
                    }
                }
            }
        });
        return result;
    }

    synchronized void clear() {
        columns.clear();
        size = 0;
    }
}
