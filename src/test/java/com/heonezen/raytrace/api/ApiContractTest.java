package com.heonezen.raytrace.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

// The API takes the game's objects as Object: a wrong one is named in an IllegalArgumentException before it reaches the engine.
class ApiContractTest {

    private final RaytraceAPI api = new RaytraceAPI(null, null);

    @Test
    void aWrongViewerIsNamedNotPassedOn() {
        assertThrows(IllegalArgumentException.class, () -> api.isBypassed(null));
        assertThrows(IllegalArgumentException.class, () -> api.isBlockVisible("not a player", 0, 64, 0));
        assertThrows(IllegalArgumentException.class, () -> api.isBlockHidden(new Object(), 0, 64, 0));
        assertThrows(IllegalArgumentException.class, () -> api.isEntityHidden(42, new Object()));
        assertThrows(IllegalArgumentException.class, () -> api.forceRevealBlock(new Object(), 0, 64, 0));
        assertThrows(IllegalArgumentException.class, () -> api.resetPlayer("not a player"));
    }

    @Test
    void aWrongLevelIsNamedAndNullIsUnprotected() {
        assertFalse(api.isWorldProtected(null));
        // Anything else would be registered as a world of its own and kept for the rest of the session.
        assertThrows(IllegalArgumentException.class, () -> api.isWorldProtected("not a level"));
    }
}
