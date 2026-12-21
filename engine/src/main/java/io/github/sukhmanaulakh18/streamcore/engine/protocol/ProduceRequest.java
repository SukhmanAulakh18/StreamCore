package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import java.util.List;

/**
 * partition -1 lets the broker choose; then exactly one record is allowed.
 * {@code leaderEpoch} -1 = unknown; {@code acks} is {@link #ACKS_LEADER} or {@link #ACKS_ALL}.
 */
public record ProduceRequest(String topic, int partition, List<ProduceRecord> records, int leaderEpoch, short acks)
        implements Request {
    public static final short ACKS_LEADER = 1;
    public static final short ACKS_ALL = -1;

    public ProduceRequest(String topic, int partition, List<ProduceRecord> records) {
        this(topic, partition, records, -1, ACKS_LEADER);
    }

    @Override public ApiKey apiKey() { return ApiKey.PRODUCE; }
}
