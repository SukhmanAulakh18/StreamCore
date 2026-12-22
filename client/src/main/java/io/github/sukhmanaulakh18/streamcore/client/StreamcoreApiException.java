package io.github.sukhmanaulakh18.streamcore.client;

/**
 * The API refused a request, or could not be reached. {@code status} is the HTTP status, or 0 when there was no
 * response; {@code code} is the last segment of the problem type (for example {@code unauthorized}). The message never
 * contains the access token.
 */
public final class StreamcoreApiException extends RuntimeException {

    private final int status;
    private final String code;

    StreamcoreApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
