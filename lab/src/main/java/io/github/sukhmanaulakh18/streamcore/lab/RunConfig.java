package io.github.sukhmanaulakh18.streamcore.lab;

import java.util.Map;
import java.util.TreeMap;

/** The resolved configuration of a run: the experiment defaults with the caller's overrides applied and checked. */
public final class RunConfig {
    private final Map<String, Object> values;

    RunConfig(Map<String, Object> values) {
        this.values = new TreeMap<>(values);
    }

    public int integer(String key) {
        return ((Number) values.get(key)).intValue();
    }

    public long longValue(String key) {
        return ((Number) values.get(key)).longValue();
    }

    public double decimal(String key) {
        return ((Number) values.get(key)).doubleValue();
    }

    public boolean has(String key) {
        return values.containsKey(key);
    }

    public Map<String, Object> asMap() {
        return Map.copyOf(values);
    }
}
