package io.github.sukhmanaulakh18.streamcore.lab;

import java.util.Locale;

/** The invariants. {@link #id()} equals the {@code Invariant} enum value of the API contract. */
public enum Invariant {
    NO_LOSS, NO_DUPLICATES, PER_KEY_ORDER, INVALID_TO_DLQ, BOUNDED_LATENCY, LAG_RECOVERS, BOUNDED_MEMORY,
    PROGRESS_AFTER_OUTAGE;

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }
}
