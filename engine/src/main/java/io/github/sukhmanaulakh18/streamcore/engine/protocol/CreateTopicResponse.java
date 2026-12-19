package io.github.sukhmanaulakh18.streamcore.engine.protocol;

public record CreateTopicResponse() implements Response {
    @Override public ApiKey apiKey() { return ApiKey.CREATE_TOPIC; }
}
