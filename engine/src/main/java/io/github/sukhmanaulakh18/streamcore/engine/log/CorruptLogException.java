package io.github.sukhmanaulakh18.streamcore.engine.log;

/**
 * The log's structure is damaged in a way recovery must not silently repair,
 * for example a gap between segments or corruption inside a sealed segment.
 */
public class CorruptLogException extends RuntimeException {
    public CorruptLogException(String message) {
        super(message);
    }

    public CorruptLogException(String message, Throwable cause) {
        super(message, cause);
    }
}
