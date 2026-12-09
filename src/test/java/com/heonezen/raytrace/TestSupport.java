package com.heonezen.raytrace;

import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.config.YamlSection;
import com.heonezen.raytrace.platform.Log;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

// Configurations built in code and the log captured, for the tests (the plugin's tests used Bukkit stand-ins for both).
public final class TestSupport {

    private TestSupport() {}

    // A section from dotted keys and values: section("worlds.world.enabled", true, "grids.blocks.size", 4).
    @SuppressWarnings("unchecked")
    public static YamlSection section(Object... keysAndValues) {
        Map<String, Object> root = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keysAndValues.length; i += 2) {
            String[] path = String.valueOf(keysAndValues[i]).split("\\.");
            Map<String, Object> current = root;
            for (int p = 0; p < path.length - 1; p++) {
                current = (Map<String, Object>) current.computeIfAbsent(path[p], ignored -> new LinkedHashMap<String, Object>());
            }
            current.put(path[path.length - 1], keysAndValues[i + 1]);
        }
        return YamlSection.of(root);
    }

    public static RaytraceConfig config(Object... keysAndValues) {
        return new RaytraceConfig(section(keysAndValues));
    }

    // The messages logged while the work runs.
    public static List<String> logOf(Runnable work) {
        List<String> messages = new CopyOnWriteArrayList<>();
        Log.capture(messages::add);
        try {
            work.run();
        } finally {
            Log.capture(null);
        }
        return messages;
    }
}
