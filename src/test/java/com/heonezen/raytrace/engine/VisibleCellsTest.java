package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.util.CellPos;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VisibleCellsTest {

    // Every cell size, including ones that do not divide a chunk (their cells straddle chunk borders).
    @ParameterizedTest(name = "cell size {0}")
    @ValueSource(ints = {1, 2, 3, 4, 5, 8, 16})
    void matchesAPlainSetAndForgetsByColumn(int size) {
        VisibleCells cells = new VisibleCells();
        cells.setHeightRange(-64, 320);
        Set<CellPos> reference = new HashSet<>();
        Random random = new Random(size);
        for (int i = 0; i < 20_000; i++) {
            CellPos cell = new CellPos(random.nextInt(80) - 40, Math.floorDiv(-64, size) + random.nextInt(384 / size), random.nextInt(80) - 40, size);
            assertEquals(reference.add(cell), cells.add(cell), "add " + cell);
        }
        assertEquals(reference.size(), cells.size());
        for (int i = 0; i < 20_000; i++) {
            int x = random.nextInt(90) - 45;
            int y = Math.floorDiv(-64, size) + random.nextInt(384 / size);
            int z = random.nextInt(90) - 45;
            assertEquals(reference.contains(new CellPos(x, y, z, size)), cells.contains(x, y, z, size));
        }
        assertEquals(reference, cells.snapshot());

        // A column holds exactly the cells whose minimum corner lies in that chunk.
        int forgotten = cells.forgetColumn(0, 0);
        int expected = (int) reference.stream().filter(cell -> cell.chunkX() == 0 && cell.chunkZ() == 0).count();
        assertEquals(expected, forgotten);
        reference.removeIf(cell -> cell.chunkX() == 0 && cell.chunkZ() == 0);
        assertEquals(reference, cells.snapshot());

        int outside = cells.forgetOutside(0, 0, 1);
        int expectedOutside = (int) reference.stream().filter(cell -> Math.abs(cell.chunkX()) > 1 || Math.abs(cell.chunkZ()) > 1).count();
        assertEquals(expectedOutside, outside);
        reference.removeIf(cell -> Math.abs(cell.chunkX()) > 1 || Math.abs(cell.chunkZ()) > 1);
        assertEquals(reference, cells.snapshot());
        assertEquals(reference.size(), cells.size());
    }

    @ParameterizedTest(name = "cell size {0}")
    @ValueSource(ints = {1, 3, 4, 5, 8, 16})
    void fillColumnKnowsExactlyTheCellsOfThatChunk(int size) {
        VisibleCells cells = new VisibleCells();
        cells.setHeightRange(-64, 320);
        Set<CellPos> reference = new HashSet<>();
        int firstX = Math.floorDiv(16 + size - 1, size);
        int lastX = Math.floorDiv(31, size);
        int firstZ = Math.floorDiv(-16 + size - 1, size);
        int lastZ = Math.floorDiv(-1, size);
        for (int cellY = Math.floorDiv(-64, size); cellY <= Math.floorDiv(319, size); cellY++) {
            for (int cellX = firstX; cellX <= lastX; cellX++) {
                for (int cellZ = firstZ; cellZ <= lastZ; cellZ++) {
                    reference.add(new CellPos(cellX, cellY, cellZ, size));
                }
            }
        }
        CellPos inside = reference.iterator().next();
        CellPos elsewhere = new CellPos(Math.floorDiv(100, size), 0, Math.floorDiv(100, size), size);
        assertTrue(cells.add(inside));
        assertTrue(cells.add(elsewhere));

        assertEquals(reference.size() - 1, cells.fillColumn(1, -1, size));
        assertEquals(reference.size() + 1, cells.size());
        Set<CellPos> expected = new HashSet<>(reference);
        expected.add(elsewhere);
        assertEquals(expected, cells.snapshot(), "only the cells whose minimum corner lies in the chunk may be known");
        for (CellPos cell : reference) {
            assertTrue(cells.contains(cell));
        }
        assertFalse(cells.contains(lastX + 1, 0, firstZ, size));
        assertFalse(cells.contains(firstX - 1, 0, firstZ, size));

        assertEquals(0, cells.fillColumn(1, -1, size));
        assertEquals(reference.size(), cells.forgetColumn(1, -1));
        assertEquals(1, cells.size());
    }

    @ParameterizedTest(name = "cell size {0}")
    @ValueSource(ints = {4, 8})
    void cellsOutsideTheWorldHeightAreNotKept(int size) {
        VisibleCells cells = new VisibleCells();
        cells.setHeightRange(0, 256);
        assertFalse(cells.add(new CellPos(0, 256 / size, 0, size)), "a cell above the world was kept");
        assertFalse(cells.add(new CellPos(0, -1, 0, size)), "a cell below the world was kept");
        assertTrue(cells.add(new CellPos(0, 0, 0, size)));
        assertTrue(cells.hasColumn(0, 0));
        cells.clear();
        assertTrue(cells.isEmpty());
        assertFalse(cells.contains(0, 0, 0, size));
    }
}
