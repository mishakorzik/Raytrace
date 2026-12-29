package com.heonezen.raytrace.engine;

import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertTrue;

class VisibilitySelfCheckTest {

    @Test
    void allVisibilityAndAntiEspChecksPass() {
        Plugin plugin = (Plugin) Proxy.newProxyInstance(
                VisibilitySelfCheckTest.class.getClassLoader(),
                new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> "Raytrace";
                    case "getLogger" -> Logger.getAnonymousLogger();
                    case "isEnabled" -> true;
                    default -> null;
                }
        );
        List<VisibilitySelfCheck.Result> results = VisibilitySelfCheck.run(plugin, null);
        for (VisibilitySelfCheck.Result result : results) {
            assertTrue(result.passed(), result.name() + ": " + result.detail());
        }
    }
}
