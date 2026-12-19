package io.github.sukhmanaulakh18.streamcore.engine.protocol;

public record ProduceResponse(int partition, long baseOffset) implements Response {
    @Override public ApiKey apiKey() { return ApiKey.PRODUCE; }
}
