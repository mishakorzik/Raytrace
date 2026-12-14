package com.heonezen.raytrace.engine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Block changes near the viewer make exactly the entity verdicts stale whose sight line they can cut.
class OcclusionChangeTest {

    // A pig-sized entity 20 blocks east of an eye at (0.5, 65.62, 0.5), judged now.
    private static PlayerState.EntityCheck judged(PlayerState state, int id) {
        PlayerState.EntityCheck check = state.newEntityCheck(id);
        check.eyeX = 0.5;
        check.eyeY = 65.62;
        check.eyeZ = 0.5;
        check.x = 20.5;
        check.y = 64.0;
        check.z = 0.5;
        check.reach = 0.9;
        check.cellVersion = state.cellVersion();
        return check;
    }

    private static boolean fresh(PlayerState state, PlayerState.EntityCheck check) {
        return check.cellVersion == state.cellVersion();
    }

    @Test
    void aBlockOnTheSightLineMakesTheVerdictStale() {
        PlayerState state = new PlayerState();
        PlayerState.EntityCheck check = judged(state, 1);
        check.hiddenSinceTick = 7L;
        state.noteOcclusionChange(10, 64, 0);
        state.applyOcclusionChanges();
        assertNotEquals(state.cellVersion(), check.cellVersion);
        // The check itself is kept: a pending hide keeps its start tick.
        assertSame(check, state.entityCheck(1));
        assertEquals(7L, check.hiddenSinceTick);
    }

    @Test
    void aBlockNextToTheEntityCountsButOneFarOffTheLineDoesNot() {
        PlayerState state = new PlayerState();
        PlayerState.EntityCheck near = judged(state, 1);
        state.noteOcclusionChange(19, 65, 1);
        state.applyOcclusionChanges();
        assertNotEquals(state.cellVersion(), near.cellVersion);

        PlayerState other = new PlayerState();
        PlayerState.EntityCheck far = judged(other, 2);
        other.noteOcclusionChange(10, 64, 6);
        other.noteOcclusionChange(10, 71, 0);
        other.noteOcclusionChange(-5, 64, 0);
        other.noteOcclusionChange(27, 64, 0);
        other.applyOcclusionChanges();
        assertTrue(fresh(other, far));
    }

    @Test
    void aBigEntityReachesFurtherFromItsLine() {
        PlayerState state = new PlayerState();
        PlayerState.EntityCheck small = judged(state, 1);
        PlayerState.EntityCheck big = judged(state, 2);
        big.reach = 4.0;
        state.noteOcclusionChange(19, 64, 4);
        state.applyOcclusionChanges();
        assertTrue(fresh(state, small));
        assertNotEquals(state.cellVersion(), big.cellVersion);
    }

    @Test
    void moreChangesThanAreKeptMakeEveryVerdictStale() {
        PlayerState state = new PlayerState();
        PlayerState.EntityCheck check = judged(state, 1);
        for (int i = 0; i <= PlayerState.OCCLUSION_CHANGES_MAX; i++) {
            state.noteOcclusionChange(-100 - i, 0, -100);
        }
        state.applyOcclusionChanges();
        assertNotEquals(state.cellVersion(), check.cellVersion);

        PlayerState section = new PlayerState();
        PlayerState.EntityCheck other = judged(section, 1);
        section.noteManyOcclusionChanges();
        section.applyOcclusionChanges();
        assertNotEquals(section.cellVersion(), other.cellVersion);
    }

    @Test
    void changesAreAppliedOnce() {
        PlayerState state = new PlayerState();
        state.noteOcclusionChange(10, 64, 0);
        state.applyOcclusionChanges();
        PlayerState.EntityCheck later = judged(state, 1);
        state.applyOcclusionChanges();
        assertTrue(fresh(state, later));
    }

    @Test
    void anEyeInsideTheEntityStillWorks() {
        PlayerState state = new PlayerState();
        PlayerState.EntityCheck check = judged(state, 1);
        check.x = check.eyeX;
        check.y = check.eyeY - check.reach * 0.5;
        check.z = check.eyeZ;
        state.noteOcclusionChange(0, 65, 1);
        state.applyOcclusionChanges();
        assertNotEquals(state.cellVersion(), check.cellVersion);
    }
}
