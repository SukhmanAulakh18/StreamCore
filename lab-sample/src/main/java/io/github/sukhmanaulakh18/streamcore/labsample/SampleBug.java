package io.github.sukhmanaulakh18.streamcore.labsample;

import java.util.Locale;

/** Seeded bugs of the order processor. {@link #id()} equals the {@code SampleBugId} enum value of the API contract. */
public enum SampleBug {
    COMMIT_BEFORE_PROCESS("Commits offsets right after poll, before the records are processed: a crash loses the batch."),
    NOT_IDEMPOTENT("Inserts the effect without an idempotency guard, so a redelivered record writes a second effect."),
    PARALLEL_BREAKS_ORDER("Processes the records of a partition on a thread pool, so records of one key overtake each other."),
    CRASH_ON_INVALID("Throws on an invalid payload and the consumer dies, instead of sending it to the DLQ."),
    NO_DEPENDENCY_TIMEOUT("Calls the pricing service with no timeout and no retry; a failed call drops the record."),
    UNBOUNDED_BUFFER("Buffers everything it fetches in an unbounded in-memory queue and never pauses the partitions."),
    SLOW_POLL_LOOP("Calls the dependency inside the poll loop with no pause, so slowness exceeds max.poll.interval.ms.");

    private final String description;

    SampleBug(String description) {
        this.description = description;
    }

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    public String description() {
        return description;
    }

    public static SampleBug fromId(String id) {
        for (SampleBug b : values()) {
            if (b.id().equals(id)) {
                return b;
            }
        }
        throw new IllegalArgumentException("Unknown sample bug: " + id);
    }
}
