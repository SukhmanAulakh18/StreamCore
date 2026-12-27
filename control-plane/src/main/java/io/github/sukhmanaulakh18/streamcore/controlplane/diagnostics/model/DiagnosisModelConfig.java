package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Builds the configured {@link DiagnosisModel}. The API key is read from the environment only. */
@Configuration(proxyBeanMethods = false)
public class DiagnosisModelConfig {

    static final String API_KEY_VARIABLE = "ANTHROPIC_API_KEY";

    @Bean
    DiagnosisModel diagnosisModel(
            StreamcoreProperties properties, ObservationRegistry observations, MeterRegistry meters) {
        return create(properties.diagnostics().model(), System::getenv, name -> { },
                new ModelTelemetry(observations, meters));
    }

    public static DiagnosisModel create(StreamcoreProperties.Diagnostics.Model config, UnaryOperator<String> env) {
        return create(config, env, name -> { });
    }

    /** As above; {@code onUnknownTool} hears of non-allowlisted tool calls (used by the evaluation). */
    public static DiagnosisModel create(StreamcoreProperties.Diagnostics.Model config, UnaryOperator<String> env,
            Consumer<String> onUnknownTool) {
        return create(config, env, onUnknownTool, ModelTelemetry.none());
    }

    private static DiagnosisModel create(StreamcoreProperties.Diagnostics.Model config, UnaryOperator<String> env,
            Consumer<String> onUnknownTool, ModelTelemetry telemetry) {
        return switch (config.provider()) {
            case NONE -> new NoModel();
            case ANTHROPIC -> {
                String key = env.apply(API_KEY_VARIABLE);
                if (key == null || key.isBlank()) {
                    throw new IllegalStateException("streamcore.diagnostics.model.provider=anthropic needs the"
                            + " environment variable " + API_KEY_VARIABLE + ", which is not set.");
                }
                yield new AnthropicDiagnosisModel(config, key, onUnknownTool, telemetry);
            }
        };
    }
}
