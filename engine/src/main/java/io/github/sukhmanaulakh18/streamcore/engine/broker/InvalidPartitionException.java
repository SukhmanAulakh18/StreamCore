package io.github.sukhmanaulakh18.streamcore.engine.broker;

public class InvalidPartitionException extends IllegalArgumentException {
    public InvalidPartitionException(String message) {
        super(message);
    }
}
