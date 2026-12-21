package io.github.sukhmanaulakh18.streamcore.engine.replication;

/** Too few in-sync replicas to satisfy acks=all (retriable). */
public class NotEnoughReplicasException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public NotEnoughReplicasException(String message) {
        super(message);
    }
}
