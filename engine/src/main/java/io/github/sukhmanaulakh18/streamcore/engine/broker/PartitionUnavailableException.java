package io.github.sukhmanaulakh18.streamcore.engine.broker;

/** The partition stopped after an I/O failure and accepts no more writes until the broker is restarted (recovery). */
public class PartitionUnavailableException extends RuntimeException {
    public PartitionUnavailableException(String partition, Throwable cause) {
        super("partition " + partition + " stopped after a write failure; restart the broker to run recovery", cause);
    }
}
