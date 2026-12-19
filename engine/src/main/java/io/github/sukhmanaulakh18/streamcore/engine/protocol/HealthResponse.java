package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** status 1 means serving. */
public record HealthResponse(byte status) implements Response {
    @Override public ApiKey apiKey() { return ApiKey.HEALTH; }
}
