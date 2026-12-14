package com.heonezen.raytrace.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

// A missing player is named in an IllegalArgumentException before it reaches the engine.
class ApiContractTest {

    private final RaytraceAPI api = new RaytraceAPI(null, null);

    @Test
    void aMissingViewerIsNamedNotPassedOn() {
        assertThrows(IllegalArgumentException.class, () -> api.isBypassed(null));
        assertThrows(IllegalArgumentException.class, () -> api.isBlockVisible(null, 0, 64, 0));
        assertThrows(IllegalArgumentException.class, () -> api.isBlockHidden(null, 0, 64, 0));
        assertThrows(IllegalArgumentException.class, () -> api.isEntityHidden(null, null));
        assertThrows(IllegalArgumentException.class, () -> api.forceRevealBlock(null, 0, 64, 0));
        assertThrows(IllegalArgumentException.class, () -> api.resetPlayer(null));
    }

    @Test
    void noWorldIsUnprotected() {
        assertFalse(api.isWorldProtected(null));
    }
}
