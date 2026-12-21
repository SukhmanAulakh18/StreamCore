package io.github.sukhmanaulakh18.streamcore.engine.replication;

/** This broker is not the leader of the partition. */
public class NotLeaderException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public NotLeaderException(String message) {
        super(message);
    }
}
