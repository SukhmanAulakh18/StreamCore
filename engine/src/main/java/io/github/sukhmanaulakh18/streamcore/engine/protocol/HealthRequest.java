package io.github.sukhmanaulakh18.streamcore.engine.protocol;

public record HealthRequest() implements Request {
    @Override public ApiKey apiKey() { return ApiKey.HEALTH; }
}
