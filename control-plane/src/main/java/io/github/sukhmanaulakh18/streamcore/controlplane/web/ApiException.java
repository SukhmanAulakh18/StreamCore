package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;

/** An error that maps directly to an RFC 9457 problem response. Messages must be safe to show to clients. */
public class ApiException extends RuntimeException {

    public record FieldError(String field, String message) {}

    private static final String TYPE_BASE = "https://streamcore.dev/problems/";

    private final HttpStatusCode status;
    private final String slug;
    private final String title;
    private final List<FieldError> errors;
    private final Long retryAfterSeconds;

    public ApiException(HttpStatusCode status, String slug, String title, String detail, List<FieldError> errors) {
        this(status, slug, title, detail, errors, null);
    }

    public ApiException(HttpStatusCode status, String slug, String title, String detail, List<FieldError> errors,
            Long retryAfterSeconds) {
        super(detail);
        this.retryAfterSeconds = retryAfterSeconds;
        this.status = status;
        this.slug = slug;
        this.title = title;
        this.errors = List.copyOf(errors);
    }

    public static ApiException validation(String field, String message) {
        return validation(List.of(new FieldError(field, message)));
    }

    public static ApiException validation(List<FieldError> errors) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation", "Validation failed", "Request is invalid.", errors);
    }

    public static ApiException notFound(String what) {
        return new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", what + " not found.", List.of());
    }

    public static ApiException conflict(String detail) {
        return new ApiException(HttpStatus.CONFLICT, "conflict", "Conflict", detail, List.of());
    }

    public static ApiException hostNotAllowed(String detail) {
        return hostNotAllowed("bootstrapServers", detail);
    }

    /** As {@link #hostNotAllowed(String)}, for a request whose host came from another field. */
    public static ApiException hostNotAllowed(String field, String detail) {
        return new ApiException(HttpStatusCode.valueOf(422), "host-not-allowed", "Host not allowed", detail, List.of(
                new FieldError(field, detail)));
    }

    /** 422: the request is well formed but cannot be done as asked (for example an empty or oversized replay plan). */
    public static ApiException unprocessable(String detail) {
        return new ApiException(HttpStatusCode.valueOf(422), "unprocessable", "Unprocessable", detail, List.of());
    }

    public static ApiException unauthorized() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                "Authentication is required or the credentials are not valid.", List.of());
    }

    public static ApiException forbidden(String detail) {
        return new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", detail, List.of());
    }

    public static ApiException tooManyRequests(long retryAfterSeconds) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too-many-requests", "Too many requests",
                "Too many failed attempts. Try again later.", List.of(), retryAfterSeconds);
    }

    public static ApiException unavailable(String detail) {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "unavailable", "Service unavailable", detail, List.of());
    }

    public HttpStatusCode status() { return status; }
    public String typeUri() { return TYPE_BASE + slug; }
    public String title() { return title; }
    public List<FieldError> errors() { return errors; }
    public Long retryAfterSeconds() { return retryAfterSeconds; }
}
