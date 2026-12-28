package io.github.sukhmanaulakh18.streamcore.controlplane;

import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.answer;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.message;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.toolUse;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties.Diagnostics.Model;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.DiagnosisModel;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.DiagnosisModelConfig;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;

/** A report with the model enabled, against a local fake of the Messages API. */
@ExtendWith(OutputCaptureExtension.class)
class DiagnosticsModelApiTest extends IntegrationTestBase {

    private static final FakeMessagesApi API = new FakeMessagesApi();
    private static final String TOPIC = "diag-model-" + UUID.randomUUID().toString().substring(0, 8);

    @TestConfiguration(proxyBeanMethods = false)
    static class FakeModel {
        @Bean
        @Primary
        DiagnosisModel fakeApiModel() {
            return DiagnosisModelConfig.create(new Model(Model.Provider.ANTHROPIC, "claude-opus-5-6", "medium", 2,
                    16000, Duration.ofSeconds(20), true, API.url(), 0), name -> FakeMessagesApi.KEY);
        }
    }

    @Autowired
    MeterRegistry meters;

    @BeforeEach
    void reset() {
        API.reset();
    }

    private JsonNode report(String cluster) {
        String diagnostics = clusterPath(cluster) + "/diagnostics";
        Response started = post(diagnostics, null);
        assertThat(started.status()).as(started.body()).isEqualTo(202);
        String path = diagnostics + "/" + started.json().get("id").asString();
        Instant deadline = Instant.now().plusSeconds(60);
        while (true) {
            JsonNode report = get(path).json();
            if (!"RUNNING".equals(report.get("status").asString())) {
                return report;
            }
            assertThat(Instant.now()).isBefore(deadline);
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private Map<String, Object> audit(String id) {
        return ownerTx(workspaceId("local"), j -> j.sql("select details::text from audit_events"
                        + " where target = :id and action = 'diagnostics.finished'")
                .param("id", id).query((rs, i) -> JSON.readValue(rs.getString(1),
                        new tools.jackson.core.type.TypeReference<Map<String, Object>>() {})).single());
    }

    @Test
    void theValidatedDiagnosisIsStoredWithTheReport(CapturedOutput output) {
        KafkaFixture.createTopic(TOPIC, 1);
        API.reply(answer(Map.of("summary", "nothing\u0000 wrong", "runbook", "dlq-inflow", "hypotheses", List.of(Map.of(
                "cause", "quiet", "confidence", "low", "explanation", "e",
                "evidence", List.of(Map.of("kind", "topic", "topic", TOPIC),
                        Map.of("kind", "topic", "topic", "made-up")))))));

        JsonNode report = report(registerKafka());

        assertThat(report.get("status").asString()).as(report.toString()).isEqualTo("DONE");
        JsonNode model = report.get("model");
        assertThat(model.get("used").asBoolean()).as(model.toString()).isTrue();
        assertThat(model.get("status").asString()).isEqualTo("OK");
        assertThat(model.get("provider").asString()).isEqualTo("anthropic");
        assertThat(model.get("summary").asString()).isEqualTo("nothing wrong");
        assertThat(model.get("droppedEvidence").asInt()).isEqualTo(1);
        assertThat(model.get("runbook").asString()).isEqualTo("dlq-inflow");
        assertThat(model.get("hypotheses").get(0).get("evidence")).hasSize(1);
        assertThat(report.toString()).doesNotContain(FakeMessagesApi.KEY);
        assertThat(output.getAll()).doesNotContain(FakeMessagesApi.KEY);
        assertThat(API.requests()).hasSize(1);
        assertThat(audit(report.get("id").asString()))
                .containsEntry("model_used", true).containsEntry("model_status", "OK")
                .doesNotContainKeys("summary", "hypotheses");
    }

    @Test
    void aFailingModelNeverFailsTheReport() {
        API.always(message("tool_use", toolUse("t1", "list_findings", Map.of())));

        JsonNode report = report(registerKafka());

        assertThat(report.get("status").asString()).as(report.toString()).isEqualTo("DONE");
        assertThat(report.get("snapshot").isNull()).isFalse();
        JsonNode model = report.get("model");
        assertThat(model.get("used").asBoolean()).isFalse();
        assertThat(model.get("status").asString()).isEqualTo("FAILED");
        assertThat(model.get("error").asString()).isEqualTo("model request failed (turn limit reached)");
        assertThat(model.get("turns").asInt()).isEqualTo(2);
        assertThat(audit(report.get("id").asString())).containsEntry("model_status", "FAILED");
    }

    @Test
    void theReportRecordsUsageLatencyAndEstimatedCost() {
        double runs = runs("ok");
        API.reply(message("claude-opus-5-6", Map.of("input_tokens", 1000, "output_tokens", 500,
                "cache_creation_input_tokens", 2000, "cache_read_input_tokens", 3000), "end_turn", noHypotheses()));

        JsonNode report = report(registerKafka());

        JsonNode model = report.get("model");
        assertThat(model.path("effort").asString("")).as(model.toString()).isEqualTo("medium");
        assertThat(model.path("inputTokens").asLong()).isEqualTo(1000);
        assertThat(model.path("cacheCreationInputTokens").asLong(-1)).isEqualTo(2000);
        assertThat(model.path("cacheReadInputTokens").asLong(-1)).isEqualTo(3000);
        assertThat(model.path("latencyMs").asLong(-1)).isNotNegative();
        // 1000 x 4.00 + 500 x 20.00 + 2000 x 5.00 + 3000 x 0.20, per million.
        assertThat(model.path("estimatedCostUsd").asDouble(-1)).isEqualTo(0.0246);
        assertThat(runs("ok")).isEqualTo(runs + 1);
    }

    @Test
    void anUnpricedServedModelHasNoCost() {
        API.reply(message("some-other-model", Map.of("input_tokens", 10, "output_tokens", 5), "end_turn",
                noHypotheses()));

        JsonNode model = report(registerKafka()).get("model");

        assertThat(model.get("model").asString()).isEqualTo("some-other-model");
        assertThat(model.has("estimatedCostUsd")).as(model.toString()).isTrue();
        assertThat(model.get("estimatedCostUsd").isNull()).isTrue();
    }

    private static Object noHypotheses() {
        return FakeMessagesApi.text("{\"hypotheses\":[],\"summary\":\"healthy\"}");
    }

    private double runs(String outcome) {
        var counter = meters.find("streamcore.diagnostics.model.runs").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }
}
