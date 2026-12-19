package io.github.sukhmanaulakh18.streamcore.engine.log;

/** A read asked for an offset below the log start (deleted by retention) or above the log end. */
public class OffsetOutOfRangeException extends RuntimeException {
    public OffsetOutOfRangeException(String message) {
        super(message);
    }
}
