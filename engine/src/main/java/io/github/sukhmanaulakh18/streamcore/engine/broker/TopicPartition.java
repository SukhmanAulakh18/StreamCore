package io.github.sukhmanaulakh18.streamcore.engine.broker;

import java.util.Objects;

/** Identifies one partition of a topic. Internal topics are allowed here, so names are not validated. */
public record TopicPartition(String topic, int partition) {
    public TopicPartition {
        Objects.requireNonNull(topic, "topic");
        if (partition < 0) throw new IllegalArgumentException("partition must be >= 0");
    }

    @Override
    public String toString() {
        return topic + "-" + partition;
    }
}
