package io.github.sukhmanaulakh18.streamcore.controlplane.observability;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Turns the two optional settings into Boot properties only when they are set, because Boot treats an empty value as
 * configured: {@code STREAMCORE_OTLP_ENDPOINT} switches trace export on, {@code STREAMCORE_LOG_FORMAT} switches
 * structured logs on. Also refuses a management port equal to the application port, which would put the unauthenticated
 * actuator endpoints on it. Registered in META-INF/spring.factories.
 */
public class ObservabilityEnvironment implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> properties = new HashMap<>();
        String endpoint = environment.getProperty("STREAMCORE_OTLP_ENDPOINT", "").strip();
        if (!endpoint.isEmpty()) {
            properties.put("management.opentelemetry.tracing.export.otlp.endpoint", endpoint);
        }
        String format = environment.getProperty("STREAMCORE_LOG_FORMAT", "").strip().toLowerCase(Locale.ROOT);
        switch (format) {
            case "", "text" -> { }
            case "json", "ecs" -> properties.put("logging.structured.format.console", "ecs");
            case "logstash" -> properties.put("logging.structured.format.console", "logstash");
            default -> throw new IllegalStateException("STREAMCORE_LOG_FORMAT must be text, json, ecs or logstash");
        }
        if (!properties.isEmpty()) {
            environment.getPropertySources().addLast(new MapPropertySource("streamcore-observability", properties));
        }
        String management = environment.getProperty("management.server.port");
        if (management != null && !management.equals("0") && !management.equals("-1")
                && management.equals(environment.getProperty("server.port", "8080"))) {
            throw new IllegalStateException("The management port must differ from the application port");
        }
    }
}
