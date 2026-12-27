package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.answer;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.message;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.text;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.toolUse;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties.Diagnostics.Model;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties.Diagnostics.Price;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What the model path records about each request, and the outcome and cost of a run. */
class ModelTelemetryTest {

    private static final FakeMessagesApi API = new FakeMessagesApi();
    private static final String SECRET_NAME = "topic-name-that-must-not-be-recorded";
    private static final DiagnosticSnapshot SNAPSHOT = new DiagnosticSnapshot(
            "c", Instant.EPOCH, Instant.EPOCH, 1000, new DiagnosticSnapshot.ClusterPart(1, 1),
            List.of(new DiagnosticSnapshot.TopicPart(SECRET_NAME, false, false, List.of())), List.of(),
            new DiagnosticSnapshot.Limits(10, 10, false, false));

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ObservationRegistry observations = ObservationRegistry.create();
    private final List<Observation.Context> spans = new ArrayList<>();

    ModelTelemetryTest() {
        observations.observationConfig().observationHandler(DefaultMeterObservationHandler.builder(meters).build());
        observations.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
            @Override
            public void onStop(Observation.Context context) {
                spans.add(context);
            }

            @Override
            public boolean supportsContext(Observation.Context context) {
                return true;
            }
        });
    }

    @BeforeEach
    void reset() {
        API.reset();
    }

    @AfterAll
    static void stop() {
        API.close();
    }

    private static Model config(Map<String, Price> prices) {
        return new Model(Model.Provider.ANTHROPIC, "claude-opus-5-6", "medium", 4, 16000, Duration.ofSeconds(20), true,
                API.url(), 0, prices, 0);
    }

    private ModelResult run(Model config) {
        try (AnthropicDiagnosisModel model = new AnthropicDiagnosisModel(config, FakeMessagesApi.KEY, name -> { },
                new ModelTelemetry(observations, meters))) {
            return model.diagnose(SNAPSHOT, List.of());
        }
    }

    private static Map<String, Object> usage(int input, int output, int creation, int read) {
        return Map.of("input_tokens", input, "output_tokens", output, "cache_creation_input_tokens", creation,
                "cache_read_input_tokens", read);
    }

    private static Map<String, String> attributes(Observation.Context context) {
        Map<String, String> all = new LinkedHashMap<>();
        context.getAllKeyValues().forEach(kv -> all.put(kv.getKey(), kv.getValue()));
        return all;
    }

    private static Object healthy() {
        return text("{\"hypotheses\":[],\"summary\":\"an answer that must not be recorded\"}");
    }

    @Test
    void everyRequestIsASpanWithItsModelAndTokensAndNoContent() {
        API.reply(message("claude-opus-5-6", usage(100, 20, 3000, 0), "tool_use",
                toolUse("t1", "get_topic", Map.of("topic", SECRET_NAME))));
        API.reply(message("claude-opus-5-6", usage(10, 30, 50, 3000), "end_turn", healthy()));

        ModelResult result = run(config(null));

        assertThat(result.outcome()).isEqualTo(ModelResult.Outcome.OK);
        assertThat(result.inputTokens()).isEqualTo(110);
        assertThat(result.cacheCreationInputTokens()).isEqualTo(3050);
        assertThat(result.cacheReadInputTokens()).isEqualTo(3000);
        // 110 x 4 + 50 x 20 + 3050 x 5 + 3000 x 0.20, per million.
        assertThat(result.estimatedCostUsd()).isEqualByComparingTo("0.017290");

        assertThat(spans).hasSize(2).allSatisfy(span -> {
            assertThat(span.getName()).isEqualTo("gen_ai.client.operation.duration");
            assertThat(span.getContextualName()).isEqualTo("chat claude-opus-5-6");
        });
        assertThat(attributes(spans.getLast())).containsExactlyInAnyOrderEntriesOf(Map.of(
                "gen_ai.operation.name", "chat",
                "gen_ai.provider.name", "anthropic",
                "gen_ai.request.model", "claude-opus-5-6",
                "gen_ai.response.model", "claude-opus-5-6",
                "gen_ai.response.finish_reasons", "end_turn",
                "gen_ai.usage.input_tokens", "3060",
                "gen_ai.usage.output_tokens", "30",
                "gen_ai.usage.cache_creation.input_tokens", "50",
                "gen_ai.usage.cache_read.input_tokens", "3000"));
        assertThat(attributes(spans.getFirst())).containsEntry("gen_ai.response.finish_reasons", "tool_use");
        assertThat(spans.toString() + meters.getMetersAsString())
                .doesNotContain(SECRET_NAME, "must not be recorded", "untrusted_cluster_data", FakeMessagesApi.KEY);

        assertThat(meters.get("gen_ai.client.token.usage").tag("gen_ai.token.type", "input").summary().totalAmount())
                .isEqualTo(3100 + 3060);
        assertThat(meters.get("gen_ai.client.token.usage").tag("gen_ai.token.type", "output").summary().totalAmount())
                .isEqualTo(50);
        assertThat(meters.get("streamcore.diagnostics.model.cache.tokens").tag("type", "read").counter().count())
                .isEqualTo(3000);
        assertThat(meters.find("gen_ai.client.operation.duration").timers())
                .extracting(t -> t.getId().getTag("gen_ai.response.finish_reasons"))
                .containsExactlyInAnyOrder("tool_use", "end_turn");
    }

    @Test
    void aFailedRequestIsASpanWithTheErrorTypeAndARunWithNoCost() {
        API.reply(429, "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"slow down\"}}");

        ModelResult result = run(config(null));

        assertThat(result.outcome()).isEqualTo(ModelResult.Outcome.ERROR);
        assertThat(result.estimatedCostUsd()).isNull();
        assertThat(spans).singleElement().satisfies(span -> assertThat(attributes(span))
                .containsEntry("error.type", "RateLimitException")
                .containsEntry("gen_ai.response.model", "none"));
    }

    @Test
    void eachEndingHasItsOutcome() {
        API.reply(message("refusal"));
        assertThat(run(config(null)).outcome()).isEqualTo(ModelResult.Outcome.REFUSAL);
        API.reply(message("max_tokens"));
        assertThat(run(config(null)).outcome()).isEqualTo(ModelResult.Outcome.MAX_TOKENS);
        API.reply(message("end_turn", text("not json")));
        assertThat(run(config(null)).outcome()).isEqualTo(ModelResult.Outcome.SCHEMA_FAILED);
        API.always(message("schema_enforcement_failed"));
        assertThat(run(config(null)).outcome()).isEqualTo(ModelResult.Outcome.SCHEMA_FAILED);
    }

    @Test
    void aConfiguredPriceIsUsedAndAnUnknownServedModelHasNoneAndIsLabelledOther() {
        Price price = new Price(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE);
        API.reply(message("claude-opus-5-5", usage(1_000_000, 0, 0, 0), "end_turn", healthy()));
        assertThat(run(config(Map.of("claude-opus-5-5", price))).estimatedCostUsd()).isEqualByComparingTo("1");

        API.reply(message("claude-opus-5-5", usage(1, 0, 0, 0), "end_turn", healthy()));
        ModelResult result = run(config(null));

        assertThat(result.estimatedCostUsd()).isNull();
        assertThat(result.model()).isEqualTo("claude-opus-5-5");
        assertThat(spans.getLast().getLowCardinalityKeyValue("gen_ai.response.model").getValue()).isEqualTo("other");
    }
}
