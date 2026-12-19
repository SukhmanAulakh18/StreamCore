package io.github.sukhmanaulakh18.streamcore.engine.protocol;

public record RequestHeader(ApiKey apiKey, short apiVersion, int correlationId) {}
