package io.github.sukhmanaulakh18.streamcore.engine.protocol;

public record CommitOffsetRequest(String group, String topic, int partition, long offset) implements Request {
    @Override public ApiKey apiKey() { return ApiKey.COMMIT_OFFSET; }
}
