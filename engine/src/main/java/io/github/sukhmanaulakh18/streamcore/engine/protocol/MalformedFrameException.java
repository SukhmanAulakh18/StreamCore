package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** A frame violated the wire format. Carries the correlation id if the header was readable, else -1. */
public class MalformedFrameException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final int correlationId;

    public MalformedFrameException(String message) {
        this(message, -1);
    }

    public MalformedFrameException(String message, int correlationId) {
        super(message);
        this.correlationId = correlationId;
    }

    public int correlationId() {
        return correlationId;
    }

    /** Returns a copy of this exception carrying the given correlation id. */
    public MalformedFrameException withCorrelationId(int id) {
        return new MalformedFrameException(getMessage(), id);
    }
}
