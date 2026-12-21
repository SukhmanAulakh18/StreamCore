package io.github.sukhmanaulakh18.streamcore.engine.replication;

/** No leader is currently elected for the partition (retriable). */
public class LeaderNotAvailableException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public LeaderNotAvailableException(String message) {
        super(message);
    }
}
