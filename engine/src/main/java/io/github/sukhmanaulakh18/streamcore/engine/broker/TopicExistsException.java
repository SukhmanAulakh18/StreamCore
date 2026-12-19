package io.github.sukhmanaulakh18.streamcore.engine.broker;

public class TopicExistsException extends RuntimeException {
    public TopicExistsException(String message) {
        super(message);
    }
}
