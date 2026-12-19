package io.github.sukhmanaulakh18.streamcore.engine.log;

import java.util.Arrays;
import java.util.Objects;

/**
 * One stored event. {@code key} may be null; {@code value} may be empty but never null.
 * Arrays are not copied, so callers must not mutate them after handing them over.
 */
public record Record(long offset, long timestamp, byte[] key, byte[] value) {

    public Record {
        Objects.requireNonNull(value, "value");
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Record r
                && offset == r.offset
                && timestamp == r.timestamp
                && Arrays.equals(key, r.key)
                && Arrays.equals(value, r.value);
    }

    @Override
    public int hashCode() {
        return Objects.hash(offset, timestamp, Arrays.hashCode(key), Arrays.hashCode(value));
    }

    @Override
    public String toString() {
        return "Record[offset=" + offset + ", timestamp=" + timestamp
                + ", keyBytes=" + (key == null ? "null" : key.length)
                + ", valueBytes=" + value.length + "]";
    }
}
