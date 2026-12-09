package com.heonezen.raytrace.engine;

import com.heonezen.raytrace.util.CellPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Neighbouring cells are sent as one batch per section: every cell must come through, and each section's cells in one run.
class CellBatchTest {

    @Test
    void cellsOfOneSectionComeInOneRun() {
        List<CellPos> cells = new ArrayList<>();
        // A 12x12x12 block of size 4 cells around a section corner, plus scattered ones, in random order.
        for (int x = -2; x < 1; x++) {
            for (int y = -2; y < 1; y++) {
                for (int z = -2; z < 1; z++) {
                    cells.add(new CellPos(x + 4, y + 4, z + 4, 4));
                }
            }
        }
        Random random = new Random(7);
        for (int i = 0; i < 200; i++) {
            cells.add(new CellPos(random.nextInt(80) - 40, random.nextInt(40) - 16, random.nextInt(80) - 40, 4));
        }
        Collections.shuffle(cells, random);

        List<CellPos> ordered = RaytraceEngine.bySection(cells);
        assertEquals(cells.size(), ordered.size());
        assertEquals(new HashSet<>(cells), new HashSet<>(ordered), "no cell is lost or added");
        Set<Long> finished = new HashSet<>();
        long previous = Long.MIN_VALUE;
        for (CellPos cell : ordered) {
            long section = CellPos.pack(cell.minBlockX() >> 4, cell.minBlockY() >> 4, cell.minBlockZ() >> 4);
            if (section != previous) {
                assertTrue(finished.add(section), "section " + section + " is split into two runs");
                previous = section;
            }
        }
    }
}
