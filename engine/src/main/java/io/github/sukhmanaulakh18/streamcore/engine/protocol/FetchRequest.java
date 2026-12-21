package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** {@code leaderEpoch} -1 = unknown. */
public record FetchRequest(String topic, int partition, long offset, int maxBytes, int leaderEpoch) implements Request {
    public FetchRequest(String topic, int partition, long offset, int maxBytes) {
        this(topic, partition, offset, maxBytes, -1);
    }

    @Override public ApiKey apiKey() { return ApiKey.FETCH; }
}
