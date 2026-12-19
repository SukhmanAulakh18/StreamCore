package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** The request header named an unsupported api version. */
public class UnsupportedVersionException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final int correlationId;

    public UnsupportedVersionException(short version, int correlationId) {
        super("unsupported api version " + version);
        this.correlationId = correlationId;
    }

    public int correlationId() {
        return correlationId;
    }
}
