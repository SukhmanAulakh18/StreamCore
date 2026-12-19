package io.github.sukhmanaulakh18.streamcore.engine.protocol;

public record TopicMetadata(String topic, short errorCode, int partitionCount) {}
