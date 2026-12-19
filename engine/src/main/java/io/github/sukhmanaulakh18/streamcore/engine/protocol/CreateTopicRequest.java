package io.github.sukhmanaulakh18.streamcore.engine.protocol;

public record CreateTopicRequest(String topic, int partitions) implements Request {
    @Override public ApiKey apiKey() { return ApiKey.CREATE_TOPIC; }
}
