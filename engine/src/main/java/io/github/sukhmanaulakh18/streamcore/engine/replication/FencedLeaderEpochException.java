package io.github.sukhmanaulakh18.streamcore.engine.replication;

/** The request carries a leader epoch that does not match the partition's current one. */
public class FencedLeaderEpochException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public FencedLeaderEpochException(String message) {
        super(message);
    }
}
