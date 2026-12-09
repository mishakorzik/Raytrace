package com.heonezen.raytrace.config;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.Reader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

// One mapping of a YAML document: what the plugin got from Bukkit's ConfigurationSection, without Bukkit.
public final class YamlSection {

    private final Map<String, Object> values;

    private YamlSection(Map<String, Object> values) {
        this.values = values;
    }

    public static YamlSection empty() {
        return new YamlSection(new LinkedHashMap<>());
    }

    // Parses a document; an empty document is an empty section. Throws on malformed YAML or a top level that is not a mapping.
    public static YamlSection parse(Reader reader) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(50);
        Object document = new Yaml(new SafeConstructor(options)).load(reader);
        if (document == null) {
            return empty();
        }
        if (!(document instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("the top level of the file is not a set of options");
        }
        return new YamlSection(normalise(map));
    }

    public static YamlSection parse(String text) {
        return parse(new java.io.StringReader(text));
    }

    // Keys as text (YAML allows numbers and booleans as keys too), nested mappings alike.
    private static Map<String, Object> normalise(Map<?, ?> map) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    // Builds a section from plain maps (self-checks and tests).
    public static YamlSection of(Map<String, ?> values) {
        return new YamlSection(new LinkedHashMap<>(values));
    }

    public Set<String> getKeys() {
        return Collections.unmodifiableSet(values.keySet());
    }

    public boolean contains(String key) {
        return values.containsKey(key);
    }

    // The raw value, or null when missing.
    public Object get(String key) {
        return values.get(key);
    }

    // A nested mapping, or null when missing or not a mapping.
    public YamlSection getSection(String key) {
        Object value = values.get(key);
        return value instanceof Map<?, ?> map ? new YamlSection(normalise(map)) : null;
    }

    // The mappings of a list (non-mapping entries are skipped).
    public List<Map<?, ?>> getMapList(String key) {
        Object value = values.get(key);
        List<Map<?, ?>> result = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> map) {
                    result.add(map);
                }
            }
        }
        return result;
    }

    // The scalars of a list as text; a single scalar counts as a list of one.
    public List<String> getStringList(String key) {
        Object value = values.get(key);
        List<String> result = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object entry : list) {
                if (entry != null && !(entry instanceof Map) && !(entry instanceof List)) {
                    result.add(String.valueOf(entry));
                }
            }
        } else if (value != null && !(value instanceof Map)) {
            result.add(String.valueOf(value));
        }
        return result;
    }

    // A copy with one value set (self-checks build configurations this way).
    public YamlSection with(String key, Object value) {
        Map<String, Object> copy = new LinkedHashMap<>(values);
        copy.put(key, value);
        return new YamlSection(copy);
    }

    // The section as plain maps.
    public Map<String, Object> asMap() {
        return Collections.unmodifiableMap(values);
    }
}
