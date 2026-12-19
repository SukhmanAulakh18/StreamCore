package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.BootstrapServers;
import java.util.List;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

class ProblemAdviceTest {

    private final ProblemAdvice advice = new ProblemAdvice();
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/x");

    private ProblemDetail body(ResponseEntity<Object> response) {
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        return (ProblemDetail) response.getBody();
    }

    @Test
    void validationIs400WithFieldErrors() {
        var response = advice.api(ApiException.validation(List.of(
                new ApiException.FieldError("name", "Is required."))), request);
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        ProblemDetail pd = body(response);
        assertThat(pd.getType().toString()).isEqualTo("https://streamcore.dev/problems/validation");
        assertThat(pd.getProperties()).containsKey("errors");
        assertThat(pd.getInstance().toString()).isEqualTo("/api/v1/x");
    }

    @Test
    void notFoundConflictAndUnavailableKeepTheirStatus() {
        assertThat(advice.api(ApiException.notFound("Cluster"), request).getStatusCode().value()).isEqualTo(404);
        assertThat(advice.api(ApiException.conflict("dup"), request).getStatusCode().value()).isEqualTo(409);
        assertThat(advice.api(ApiException.unavailable("busy"), request).getStatusCode().value()).isEqualTo(503);
    }

    @Test
    void disallowedHostIs422() {
        try {
            BootstrapServers.requireAllowed(BootstrapServers.parse("169.254.169.254:9092"), List.of("localhost"));
        } catch (ApiException e) {
            assertThat(advice.api(e, request).getStatusCode().value()).isEqualTo(422);
            return;
        }
        throw new AssertionError("expected a 422");
    }

    @Test
    void kafkaFailuresAre502WithAShortDetail() {
        var response = advice.kafka(new TimeoutException("Timed out waiting for a node assignment. ".repeat(20)), request);
        assertThat(response.getStatusCode().value()).isEqualTo(502);
        ProblemDetail pd = body(response);
        assertThat(pd.getDetail()).startsWith("Kafka request failed (TimeoutException)").hasSizeLessThanOrEqualTo(200);
    }

    @Test
    void unknownErrorsAre500WithoutLeakingTheMessage() {
        var response = advice.unknown(new IllegalStateException("jdbc:postgresql://secret-host/db password=x"), request);
        assertThat(response.getStatusCode().value()).isEqualTo(500);
        ProblemDetail pd = body(response);
        assertThat(pd.getDetail()).isEqualTo("internal error");
        assertThat(pd.getProperties()).isNull();
    }

    @Test
    void typeMismatchIs400() {
        var e = new org.springframework.web.method.annotation.MethodArgumentTypeMismatchException(
                "abc", Integer.class, "limit", null, new NumberFormatException());
        assertThat(advice.typeMismatch(e, request).getStatusCode().value()).isEqualTo(400);
    }
}
