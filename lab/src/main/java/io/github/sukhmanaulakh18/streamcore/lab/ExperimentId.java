package io.github.sukhmanaulakh18.streamcore.lab;

import java.util.Locale;

/** The experiments. {@link #id()} equals the {@code ExperimentId} enum value of the API contract. */
public enum ExperimentId {
    DUPLICATE, DELAY, REORDER, INVALID_SCHEMA, SLOW_CONSUMER, CONSUMER_CRASH, DEPENDENCY_FAILURE, BURST, SATURATION;

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static ExperimentId fromId(String id) {
        for (ExperimentId e : values()) {
            if (e.id().equals(id)) {
                return e;
            }
        }
        throw new IllegalArgumentException("Unknown experiment: " + id);
    }
}
