package com.heonezen.raytrace.util;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Glass panes and bars are drawn see-through and hide nothing; doors and trapdoors are drawn solid and keep hiding.
class SeeThroughTest {

    @Test
    void panesAndBarsAreSeeThroughButDoorsAreNot() {
        assertTrue(NmsBlockReader.isSeeThrough(Material.GLASS_PANE));
        assertTrue(NmsBlockReader.isSeeThrough(Material.RED_STAINED_GLASS_PANE));
        assertTrue(NmsBlockReader.isSeeThrough(Material.IRON_BARS));
        assertFalse(NmsBlockReader.isSeeThrough(Material.OAK_DOOR));
        assertFalse(NmsBlockReader.isSeeThrough(Material.IRON_TRAPDOOR));
        // A full glass block never blocked a sight line: it does not occlude, so it needs no special case.
        assertFalse(NmsBlockReader.isSeeThrough(Material.GLASS));
        assertFalse(NmsBlockReader.isSeeThrough(Material.STONE));
    }
}
