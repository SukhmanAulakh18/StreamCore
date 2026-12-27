package io.github.sukhmanaulakh18.streamcore.controlplane;

import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.message;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.text;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties.Diagnostics.Model;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.DiagnosisModel;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.DiagnosisModelConfig;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/** The daily token budget: the first report of the day spends it, the next is written by the rules alone. */
@TestPropertySource(properties = "streamcore.diagnostics.model.daily-token-budget=1000")
class DiagnosticsModelBudgetTest extends IntegrationTestBase {

    private static final FakeMessagesApi API = new FakeMessagesApi();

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

    @Test
    void overTheBudgetTheModelIsNotCalledAndTheReportSaysWhy() {
        // Reports of earlier test classes share this database; start from an empty day.
        ownerTx(workspaceId("local"), j -> j.sql("delete from diagnostic_reports").update());
        API.always(message("claude-opus-5-6", Map.of("input_tokens", 100, "output_tokens", 100,
                "cache_creation_input_tokens", 400, "cache_read_input_tokens", 400), "end_turn",
                text("{\"hypotheses\":[],\"summary\":\"healthy\"}")));
        String cluster = registerKafka();

        JsonNode first = report(cluster);
        assertThat(first.get("model").get("status").asString()).isEqualTo("OK");
        assertThat(API.requests()).hasSize(1);

        JsonNode second = report(cluster);

        assertThat(second.get("status").asString()).isEqualTo("DONE");
        assertThat(second.get("snapshot").isNull()).isFalse();
        JsonNode model = second.get("model");
        assertThat(model.get("status").asString()).as(model.toString()).isEqualTo("SKIPPED_BUDGET");
        assertThat(model.get("used").asBoolean()).isFalse();
        assertThat(model.get("reason").asString()).contains("daily model token budget");
        assertThat(API.requests()).hasSize(1);
        assertThat(meters.get("streamcore.diagnostics.model.runs").tag("outcome", "skipped_budget").counter().count())
                .isEqualTo(1);
    }
}
