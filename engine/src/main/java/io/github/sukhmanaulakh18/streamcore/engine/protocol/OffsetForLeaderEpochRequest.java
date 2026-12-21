package io.github.sukhmanaulakh18.streamcore.engine.protocol;

public record OffsetForLeaderEpochRequest(String topic, int partition, int leaderEpoch, int requestedEpoch)
        implements Request {
    @Override public ApiKey apiKey() { return ApiKey.OFFSET_FOR_LEADER_EPOCH; }
}
