package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.sql.SQLException;
import org.apache.kafka.common.KafkaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Turns every failure into {@code application/problem+json}. Never exposes stack traces. */
@RestControllerAdvice
public class ProblemAdvice extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemAdvice.class);
    private static final String TYPE_BASE = "https://streamcore.dev/problems/";
    private static final int MAX_DETAIL = 200;

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Object> api(ApiException e, HttpServletRequest request) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(e.status(), e.getMessage());
        pd.setType(URI.create(e.typeUri()));
        pd.setTitle(e.title());
        if (!e.errors().isEmpty()) {
            pd.setProperty("errors", e.errors());
        }
        if (e.retryAfterSeconds() != null) {
            return ResponseEntity.status(pd.getStatus()).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfterSeconds())).body(withInstance(pd, request));
        }
        return respond(pd, request);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Object> typeMismatch(MethodArgumentTypeMismatchException e, HttpServletRequest request) {
        return api(ApiException.validation(e.getName(), "Has the wrong type."), request);
    }

    @ExceptionHandler(KafkaException.class)
    ResponseEntity<Object> kafka(KafkaException e, HttpServletRequest request) {
        log.warn("Kafka request failed: {}", e.getClass().getSimpleName());
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, kafkaDetail(e));
        pd.setType(URI.create(TYPE_BASE + "kafka-unavailable"));
        pd.setTitle("Kafka unavailable");
        return respond(pd, request);
    }

    @ExceptionHandler(io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCryptoException.class)
    ResponseEntity<Object> crypto(io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCryptoException e,
            HttpServletRequest request) {
        log.warn("Credential crypto failure: {}", e.getMessage());
        return api(ApiException.unavailable(e.getMessage()), request);
    }

    /**
     * Text PostgreSQL cannot store (a NUL character, in a column or inside JSON) comes from the request, so it is the
     * caller's error. Everything else the database refuses stays a 500.
     */
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Object> database(DataAccessException e, HttpServletRequest request) {
        if (e.getMostSpecificCause() instanceof SQLException sql
                && ("22021".equals(sql.getSQLState()) || "22P05".equals(sql.getSQLState()))) {
            return api(ApiException.validation("body", "Text must not contain the NUL character."), request);
        }
        return unknown(e, request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> unknown(Exception e, HttpServletRequest request) {
        log.error("Unhandled error on {} {}", request.getMethod(), request.getRequestURI(), e);
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "internal error");
        pd.setType(URI.create(TYPE_BASE + "internal"));
        pd.setTitle("Internal error");
        return respond(pd, request);
    }

    /** A short, safe summary of a Kafka failure: class name and a bounded message. */
    public static String kafkaDetail(Throwable e) {
        String message = e.getMessage() == null ? "" : ": " + e.getMessage();
        String text = "Kafka request failed (" + e.getClass().getSimpleName() + ")" + message;
        return text.length() > MAX_DETAIL ? text.substring(0, MAX_DETAIL) : text;
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response == null || !(response.getBody() instanceof ProblemDetail pd)) {
            return response;
        }
        HttpHeaders out = new HttpHeaders();
        out.putAll(response.getHeaders());
        out.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        return new ResponseEntity<>(pd, out, statusCode);
    }

    private static ProblemDetail withInstance(ProblemDetail pd, HttpServletRequest request) {
        try {
            pd.setInstance(URI.create(request.getRequestURI()));
        } catch (IllegalArgumentException ignored) {
            // leave instance unset for a URI that cannot be represented
        }
        return pd;
    }

    private static ResponseEntity<Object> respond(ProblemDetail pd, HttpServletRequest request) {
        try {
            pd.setInstance(URI.create(request.getRequestURI()));
        } catch (IllegalArgumentException ignored) {
            // leave instance unset for a URI that cannot be represented
        }
        return ResponseEntity.status(pd.getStatus()).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(pd);
    }
}
