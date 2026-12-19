package io.github.sukhmanaulakh18.streamcore.engine.protocol;

public record FetchOffsetRequest(String group, String topic, int partition) implements Request {
    @Override public ApiKey apiKey() { return ApiKey.FETCH_OFFSET; }
}
