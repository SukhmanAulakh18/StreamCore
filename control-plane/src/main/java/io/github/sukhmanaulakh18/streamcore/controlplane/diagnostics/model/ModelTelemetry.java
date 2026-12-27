package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;

/**
 * One span and timer per model request, and its token counts, named after the OpenTelemetry GenAI conventions. Only
 * model ids, a stop reason and counts are recorded: never a prompt, an answer or anything from the snapshot.
 */
public record ModelTelemetry(ObservationRegistry observations, MeterRegistry meters) {

    public static final String DURATION = "gen_ai.client.operation.duration";
    public static final String TOKEN_USAGE = "gen_ai.client.token.usage";
    public static final String CACHE_TOKENS = "streamcore.diagnostics.model.cache.tokens";

    /** Records nothing anyone reads; for the evaluation and tests. */
    static ModelTelemetry none() {
        return new ModelTelemetry(ObservationRegistry.NOOP, new SimpleMeterRegistry());
    }

    /**
     * Starts the span of one request. Every low-cardinality key is set here, because a meter must have the same tag
     * names every time.
     */
    Observation start(StreamcoreProperties.Diagnostics.Model config) {
        return Observation.createNotStarted(DURATION, observations)
                .contextualName("chat " + config.model())
                .lowCardinalityKeyValue("gen_ai.operation.name", "chat")
                .lowCardinalityKeyValue("gen_ai.provider.name", AnthropicDiagnosisModel.PROVIDER)
                .lowCardinalityKeyValue("gen_ai.request.model", config.model())
                .lowCardinalityKeyValue("gen_ai.response.model", "none")
                .lowCardinalityKeyValue("gen_ai.response.finish_reasons", "none")
                .start();
    }

    /** Adds what the response reported. {@code responseModel} and {@code stopReason} are from fixed sets. */
    void response(Observation observation, StreamcoreProperties.Diagnostics.Model config, String responseModel,
            String stopReason, long input, long output, long cacheCreation, long cacheRead) {
        // The conventions count cached tokens as input tokens; the API reports them apart.
        long allInput = input + cacheCreation + cacheRead;
        observation.lowCardinalityKeyValue("gen_ai.response.model", responseModel)
                .lowCardinalityKeyValue("gen_ai.response.finish_reasons", stopReason)
                .highCardinalityKeyValue("gen_ai.usage.input_tokens", Long.toString(allInput))
                .highCardinalityKeyValue("gen_ai.usage.output_tokens", Long.toString(output))
                .highCardinalityKeyValue("gen_ai.usage.cache_creation.input_tokens", Long.toString(cacheCreation))
                .highCardinalityKeyValue("gen_ai.usage.cache_read.input_tokens", Long.toString(cacheRead));
        Tags tags = Tags.of("gen_ai.operation.name", "chat", "gen_ai.provider.name", AnthropicDiagnosisModel.PROVIDER,
                "gen_ai.request.model", config.model(), "gen_ai.response.model", responseModel);
        usage(tags.and("gen_ai.token.type", "input"), allInput);
        usage(tags.and("gen_ai.token.type", "output"), output);
        meters.counter(CACHE_TOKENS, "type", "creation").increment(cacheCreation);
        meters.counter(CACHE_TOKENS, "type", "read").increment(cacheRead);
    }

    private void usage(Tags tags, long tokens) {
        DistributionSummary.builder(TOKEN_USAGE).tags(tags).register(meters).record(tokens);
    }
}
