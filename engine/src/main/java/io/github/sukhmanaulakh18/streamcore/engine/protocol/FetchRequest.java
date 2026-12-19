package io.github.sukhmanaulakh18.streamcore.engine.protocol;

public record FetchRequest(String topic, int partition, long offset, int maxBytes) implements Request {
    @Override public ApiKey apiKey() { return ApiKey.FETCH; }
}
