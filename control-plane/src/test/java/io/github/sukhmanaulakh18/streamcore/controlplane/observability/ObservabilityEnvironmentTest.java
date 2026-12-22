package io.github.sukhmanaulakh18.streamcore.controlplane.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

class ObservabilityEnvironmentTest {

    private static final String ENDPOINT = "management.opentelemetry.tracing.export.otlp.endpoint";
    private static final String FORMAT = "logging.structured.format.console";

    private static MockEnvironment processed(MockEnvironment env) {
        new ObservabilityEnvironment().postProcessEnvironment(env, new SpringApplication());
        return env;
    }

    @Test
    void nothingIsSetUnlessAskedFor() {
        MockEnvironment env = processed(new MockEnvironment()
                .withProperty("STREAMCORE_OTLP_ENDPOINT", "  ").withProperty("STREAMCORE_LOG_FORMAT", ""));
        assertThat(env.containsProperty(ENDPOINT)).isFalse();
        assertThat(env.containsProperty(FORMAT)).isFalse();
    }

    @Test
    void theEndpointAndTheLogFormatMapToBootProperties() {
        MockEnvironment env = processed(new MockEnvironment()
                .withProperty("STREAMCORE_OTLP_ENDPOINT", "http://collector:4318/v1/traces")
                .withProperty("STREAMCORE_LOG_FORMAT", "json"));
        assertThat(env.getProperty(ENDPOINT)).isEqualTo("http://collector:4318/v1/traces");
        assertThat(env.getProperty(FORMAT)).isEqualTo("ecs");
        assertThat(processed(new MockEnvironment().withProperty("STREAMCORE_LOG_FORMAT", "logstash")).getProperty(FORMAT))
                .isEqualTo("logstash");
    }

    @Test
    void anUnknownLogFormatOrASharedPortStopsTheStart() {
        assertThatThrownBy(() -> processed(new MockEnvironment().withProperty("STREAMCORE_LOG_FORMAT", "xml")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> processed(new MockEnvironment()
                .withProperty("server.port", "8080").withProperty("management.server.port", "8080")))
                .isInstanceOf(IllegalStateException.class);
    }
}
