package io.github.sukhmanaulakh18.streamcore.engine.broker;

/** The partition's bounded write queue is full. Retriable: the client should back off and retry. */
public class BrokerOverloadedException extends RuntimeException {
    public BrokerOverloadedException(String partition) {
        super("partition " + partition + " is overloaded: its write queue is full; back off and retry");
    }
}
