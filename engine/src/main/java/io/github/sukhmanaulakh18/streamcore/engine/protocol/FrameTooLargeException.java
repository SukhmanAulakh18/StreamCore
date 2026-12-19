package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** A frame size exceeded the configured maximum. */
public class FrameTooLargeException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public FrameTooLargeException(String message) {
        super(message);
    }
}
