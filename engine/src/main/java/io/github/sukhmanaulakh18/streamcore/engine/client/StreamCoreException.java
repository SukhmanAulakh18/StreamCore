package io.github.sukhmanaulakh18.streamcore.engine.client;

import io.github.sukhmanaulakh18.streamcore.engine.protocol.ErrorCode;

/** The server answered a request with an error response. */
public class StreamCoreException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final ErrorCode code;

    public StreamCoreException(ErrorCode code, String message) {
        super(code + ": " + message);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }

    public boolean retriable() {
        return code.retriable();
    }
}
