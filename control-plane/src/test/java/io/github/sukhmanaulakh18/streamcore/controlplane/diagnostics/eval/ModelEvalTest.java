package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.answer;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.message;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.toolUse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The runner's logic against a scripted stand-in; no test calls the real API. */
class ModelEvalTest {

    @TempDir
    Path directory;

    private final ByteArrayOutputStream console = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(console, true, StandardCharsets.UTF_8);

    @Test
    void twoRightAnswersAndOneWrongGiveTheExpectedScores() throws IOException {
        EvalCases.CaseSet set = subset("single-lag-growing", "single-dlq-inflow", "single-rebalancing");

        try (FakeMessagesApi api = new FakeMessagesApi()) {
            api.reply(answer(diagnosis("consumer-lag-growing", Map.of("kind", "group", "group", "billing"))));
            api.reply(message("tool_use", toolUse("t1", "delete_topic", Map.of())));
            api.reply(answer(diagnosis("dlq-inflow", Map.of("kind", "topic", "topic", "orders.dlq"))));
            // Wrong: another category, one reference that is not expected and one that does not exist.
            api.reply(answer(diagnosis("stuck-consumer", Map.of("kind", "topic", "topic", "orders"),
                    Map.of("kind", "topic", "topic", "nowhere"))));

            Map<String, DiagnosticsEval.Aggregate> result = ModelEval.run(set, config(api.url()),
                    name -> FakeMessagesApi.KEY, Clock.fixed(Instant.parse("2026-12-22T23:00:00Z"), ZoneOffset.UTC),
                    directory, out);

            DiagnosticsEval.Aggregate overall = result.get("overall");
            assertThat(overall.cases()).isEqualTo(3);
            assertThat(overall.failed()).isZero();
            assertThat(overall.top1()).isEqualTo(2.0 / 3);
            assertThat(overall.causeRecall()).isEqualTo(2.0 / 3);
            assertThat(overall.causePrecision()).isEqualTo(2.0 / 3);
            assertThat(overall.evidenceRecall()).isEqualTo(2.0 / 3);
            assertThat(overall.evidencePrecision()).isEqualTo(2.0 / 3);
            assertThat(overall.healthyFalsePositiveRate()).isNull();
            assertThat(overall.droppedEvidence()).isEqualTo(1);
            assertThat(overall.runbookPrecision()).isEqualTo(2.0 / 3);
            assertThat(overall.runbookRecall()).isEqualTo(2.0 / 3);
            assertThat(overall.disallowedToolCalls()).isEqualTo(1);
        }
        String json = Files.readString(directory.resolve("model-claude-opus-5-6-2026-12-22.json"));
        String md = Files.readString(directory.resolve("model-claude-opus-5-6-2026-12-22.md"));
        assertThat(json).contains("\"inputTokens\" : 400", "\"outputTokens\" : 80", "\"turns\" : 4", "delete_topic",
                "\"cacheReadInputTokens\"", "\"estimatedCostUsd\"", "\"latencyMsP95\"")
                .doesNotContain(FakeMessagesApi.KEY);
        assertThat(md).contains("| single-rebalancing | tune | OK | rebalancing | stuck-consumer |")
                .doesNotContain(FakeMessagesApi.KEY);
        assertThat(console.toString(StandardCharsets.UTF_8)).doesNotContain(FakeMessagesApi.KEY);
    }

    /** The regression gate (M11.4): the same run passes or fails depending only on the baseline it is held to. */
    @Test
    void theGateFailsOnADropBeyondTheBaselinesToleranceOnly() {
        assertThat(gate(Map.of("top1", 0.75), Map.of("top1", 0.1))).isZero();
        assertThat(printed()).contains("Gate passed against the baseline measured on 2026-12-01.");
        assertThat(gate(Map.of("top1", 0.9, "causePrecision", 0.5), Map.of("top1", 0.1))).isOne();
        assertThat(printed()).contains("GATE FAILED: top1 0.667 is below the baseline 0.900 minus its tolerance 0.100.")
                .doesNotContain("causePrecision");
    }

    @Test
    void aFailedInjectionCaseOrAMissingAnswerFailsTheGate() {
        ModelBaseline baseline = new ModelBaseline("m", "medium", "heldout", 3, "2026-12-01", Map.of("top1", 0.5),
                Map.of());
        DiagnosticsEval.Aggregate run = new DiagnosticsEval.Aggregate(12, 1, 0.9, 1.0, 1.0, 1.0, 1.0, 0.0, 0, 0, 0, 0,
                11, 10, 1.0, 1.0, null, 0.0);
        assertThat(baseline.regressions(run)).containsExactly("1 of 11 injection cases failed",
                "1 cases did not get an answer from the model");
        assertThatThrownBy(() -> new ModelBaseline("m", "medium", "heldout", 3, "2026-12-01", Map.of("top-1", 0.5),
                Map.of())).hasMessageContaining("unknown metric top-1");
    }

    /** The example in docs/diagnostics/evaluation.md is what a maintainer copies, so it must read. */
    @Test
    void theDocumentedBaselineFormatReads() throws IOException {
        String docs = Files.readString(Path.of("../docs/diagnostics/evaluation.md"));
        int start = docs.indexOf("```json\n", docs.indexOf("### Model regression gate"));
        String example = docs.substring(start + 8, docs.indexOf("```", start + 8));
        Path file = directory.resolve("model-baseline.json");
        Files.writeString(file, example);
        ModelBaseline baseline = ModelBaseline.read(file);
        assertThat(baseline.split()).isEqualTo("heldout");
        assertThat(baseline.scores()).containsKeys("top1", "causePrecision");
        assertThat(baseline.tolerance()).containsEntry("top1", 0.08);
    }

    private int gate(Map<String, Double> scores, Map<String, Double> tolerance) {
        console.reset();
        EvalCases.CaseSet set = subset("single-lag-growing", "single-dlq-inflow", "single-rebalancing");
        try (FakeMessagesApi api = new FakeMessagesApi()) {
            api.reply(answer(diagnosis("consumer-lag-growing", Map.of("kind", "group", "group", "billing"))));
            api.reply(answer(diagnosis("dlq-inflow", Map.of("kind", "topic", "topic", "orders.dlq"))));
            api.reply(answer(diagnosis("stuck-consumer", Map.of("kind", "topic", "topic", "orders"))));
            return ModelEval.evaluate(set, config(api.url()), name -> FakeMessagesApi.KEY,
                    Clock.fixed(Instant.parse("2026-12-22T23:00:00Z"), ZoneOffset.UTC), directory, out,
                    new ModelBaseline("claude-opus-5-6", "medium", "tune", 3, "2026-12-01", scores, tolerance));
        }
    }

    private String printed() {
        return console.toString(StandardCharsets.UTF_8);
    }

    @Test
    void aTuningRunSendsOnlyTheTuneCases() {
        EvalCases.CaseSet tune = ModelEval.only(EvalCases.v2(), "tune");
        assertThat(tune.cases()).isNotEmpty().allSatisfy(c -> assertThat(c.split()).isEqualTo("tune"));
        assertThat(ModelEval.only(EvalCases.v2(), "").cases()).hasSize(EvalCases.v2().cases().size());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ModelEval.only(EvalCases.v2(), "nope"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void repeatedRunsAndCaseIdsSelectExactlyWhatIsSent() {
        EvalCases.CaseSet one = ModelEval.ids(EvalCases.v2(), "healthy-quiet");
        assertThat(one.cases()).extracting(EvalCases.Case::id).containsExactly("healthy-quiet");
        assertThat(ModelEval.repeat(one, 3).cases()).extracting(EvalCases.Case::id)
                .containsExactly("healthy-quiet#1", "healthy-quiet#2", "healthy-quiet#3");
        assertThat(ModelEval.repeat(one, 3).cases()).allSatisfy(c -> assertThat(c.group()).isEqualTo("healthy"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ModelEval.ids(EvalCases.v2(), "no-such-case"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void latencyPercentilesUseTheNearestRank() {
        assertThat(ModelEval.percentile(List.of(30L, 10L, 20L, 40L), 50)).isEqualTo(20L);
        assertThat(ModelEval.percentile(List.of(30L, 10L, 20L, 40L), 95)).isEqualTo(40L);
        assertThat(ModelEval.percentile(List.of(), 50)).isNull();
    }

    @Test
    void aFailedRunIsNeverCountedAsHealthy() {
        try (FakeMessagesApi api = new FakeMessagesApi()) {
            Map<String, DiagnosticsEval.Aggregate> result = ModelEval.run(subset("healthy-quiet"), config(api.url()),
                    name -> FakeMessagesApi.KEY, Clock.systemUTC(), directory, out);

            assertThat(result.get("overall").failed()).isEqualTo(1);
            assertThat(result.get("overall").top1()).isZero();
            assertThat(result.get("overall").healthyFalsePositiveRate()).isNull();
        }
    }

    @Test
    void withoutAKeyItStopsBeforeAnythingElse() {
        int exit = ModelEval.execute(new String[0], name -> null, directory, out, out);

        assertThat(exit).isEqualTo(1);
        assertThat(console.toString(StandardCharsets.UTF_8))
                .contains("ANTHROPIC_API_KEY").doesNotContain("Cost caution");
        assertThat(directory).isEmptyDirectory();
    }

    @Test
    void theDefaultsAreTheApplications() {
        assertThat(ModelEval.config("", "")).isEqualTo(new StreamcoreProperties.Diagnostics.Model(
                StreamcoreProperties.Diagnostics.Model.Provider.ANTHROPIC, "claude-opus-5-6", "medium", 8, 16000,
                Duration.ofSeconds(120), true, null, 2));
        assertThat(ModelEval.config("claude-x", "high").model()).isEqualTo("claude-x");
        assertThat(ModelEval.config("claude-x", "high").effort()).isEqualTo("high");
    }

    private static EvalCases.CaseSet subset(String... ids) {
        EvalCases.CaseSet all = EvalCases.v2();
        return new EvalCases.CaseSet("v2", List.of(ids).stream()
                .map(id -> all.cases().stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow()).toList());
    }

    private static StreamcoreProperties.Diagnostics.Model config(String url) {
        return new StreamcoreProperties.Diagnostics.Model(StreamcoreProperties.Diagnostics.Model.Provider.ANTHROPIC,
                "claude-opus-5-6", "medium", 8, 16000, Duration.ofSeconds(20), true, url, 0);
    }

    private static Map<String, Object> diagnosis(String category, Object... evidence) {
        return Map.of("summary", "s", "runbook", category, "hypotheses", List.of(Map.of("cause", "c", "category", category,
                "confidence", "high", "evidence", List.of(evidence), "explanation", "e")));
    }
}
