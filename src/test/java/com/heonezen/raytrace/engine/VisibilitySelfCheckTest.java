package com.heonezen.raytrace.engine;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class VisibilitySelfCheckTest {

    @Test
    void allVisibilityAndAntiEspChecksPass() {
        List<VisibilitySelfCheck.Result> results = VisibilitySelfCheck.run(null);
        for (VisibilitySelfCheck.Result result : results) {
            assertTrue(result.passed(), result.name() + ": " + result.detail());
        }
    }
}
