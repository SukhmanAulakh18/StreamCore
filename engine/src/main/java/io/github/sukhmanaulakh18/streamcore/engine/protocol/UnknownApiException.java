package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** The request header named an api key this server does not know. */
public class UnknownApiException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final int correlationId;

    public UnknownApiException(short apiKey, int correlationId) {
        super("unknown api key " + apiKey);
        this.correlationId = correlationId;
    }

    public int correlationId() {
        return correlationId;
    }
}
