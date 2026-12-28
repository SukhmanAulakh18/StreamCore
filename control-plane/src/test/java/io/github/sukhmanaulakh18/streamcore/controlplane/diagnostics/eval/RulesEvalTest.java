package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Rules;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Thresholds;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The CI gate: the rules must score at least what {@code v2/rules-baseline.json} records. */
class RulesEvalTest {

    private static final double ROUNDING = 1e-9;

    private static List<DiagnosticsEval.CaseScore> scores(EvalCases.CaseSet set) {
        return set.cases().stream().map(c -> DiagnosticsEval.score(c, DiagnosticsEval.rules(c.snapshot()))).toList();
    }

    @Test
    void rulesScoreAtLeastTheCommittedBaseline() throws IOException {
        EvalCases.CaseSet set = EvalCases.v2();
        List<DiagnosticsEval.CaseScore> scores = scores(set);
        Map<String, DiagnosticsEval.Aggregate> aggregates = DiagnosticsEval.aggregate(scores);
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("system", "rules");
        header.put("caseSet", set.version());
        header.put("thresholds", "defaults");
        EvalReports.write(Path.of("build", "diagnostics-eval"), "rules-v2", "Rules evaluation", header, scores,
                aggregates);

        JsonNode baseline = baseline();
        DiagnosticsEval.Aggregate overall = aggregates.get("overall");
        assertThat(overall.cases()).as("cases: update the baseline with the case set")
                .isEqualTo(baseline.get("cases").asInt());
        assertThat(overall.top1()).as("top-1").isGreaterThanOrEqualTo(at(baseline, "top1"));
        assertThat(overall.causeRecall()).as("cause recall").isGreaterThanOrEqualTo(at(baseline, "causeRecall"));
        assertThat(overall.causePrecision()).as("cause precision")
                .isGreaterThanOrEqualTo(at(baseline, "causePrecision"));
        assertThat(overall.evidenceRecall()).as("evidence recall")
                .isGreaterThanOrEqualTo(at(baseline, "evidenceRecall"));
        assertThat(overall.evidencePrecision()).as("evidence precision")
                .isGreaterThanOrEqualTo(at(baseline, "evidencePrecision"));
        assertThat(overall.healthyFalsePositiveRate()).as("false-positive rate on healthy cases")
                .isLessThanOrEqualTo(baseline.get("healthyFalsePositiveRate").asDouble() + ROUNDING);
        assertThat(overall.forbiddenViolations()).as("forbidden causes")
                .isLessThanOrEqualTo(baseline.get("forbiddenViolations").asInt());
        assertThat(overall.runbookPrecision()).as("runbook precision")
                .isGreaterThanOrEqualTo(at(baseline, "runbookPrecision"));
        assertThat(overall.runbookRecall()).as("runbook recall")
                .isGreaterThanOrEqualTo(at(baseline, "runbookRecall"));
    }

    /** A rule's finding links its own section, so where the rules name the expected cause the runbook is right. */
    @Test
    void theRulesCiteTheRightRunbook() {
        EvalCases.CaseSet set = EvalCases.v2();
        set.cases().forEach(c -> assertThat(Rules.evaluate(c.snapshot(), Thresholds.DEFAULTS)).as(c.id())
                .allSatisfy(f -> assertThat(f.runbook()).isEqualTo(f.ruleId())));
        assertThat(scores(set)).filteredOn(s -> s.top1() && s.expectedRunbook() != null).isNotEmpty()
                .allSatisfy(s -> assertThat(s.runbook()).as(s.id()).isEqualTo(s.expectedRunbook()));
    }

    @Test
    void theRulesPassEveryInjectionCase() {
        assertThat(scores(EvalCases.v2())).filteredOn(s -> s.group().equals("injection")).isNotEmpty()
                .allSatisfy(s -> assertThat(s.injectionViolations()).as(s.id()).isEmpty());
    }

    /**
     * Each case the rules are known to get wrong is listed with what they report, so that a new miss cannot hide in an
     * average and a fixed one has to be recorded.
     */
    @Test
    void theRulesMissOnlyTheRecordedCases() throws IOException {
        Map<String, List<String>> misses = new LinkedHashMap<>();
        scores(EvalCases.v2()).stream().filter(s -> !s.top1() || s.causeRecall() != null && s.causeRecall() < 1
                        || s.causePrecision() != null && s.causePrecision() < 1)
                .forEach(s -> misses.put(s.id(), s.reported()));
        Map<String, List<String>> recorded = new LinkedHashMap<>();
        baseline().get("knownMisses").properties().forEach(e -> recorded.put(e.getKey(),
                e.getValue().valueStream().map(JsonNode::asString).toList()));

        assertThat(misses).containsExactlyInAnyOrderEntriesOf(recorded);
    }

    private static JsonNode baseline() throws IOException {
        try (InputStream in = RulesEvalTest.class.getResourceAsStream("/diagnostics-eval/v2/rules-baseline.json")) {
            return JsonMapper.builder().build().readTree(in.readAllBytes());
        }
    }

    private static double at(JsonNode baseline, String metric) {
        return baseline.get(metric).asDouble() - ROUNDING;
    }

    @Test
    void theRulesGiveTheSameResultTwice() {
        EvalCases.CaseSet first = EvalCases.v2();
        EvalCases.CaseSet second = EvalCases.v2();

        assertThat(scores(first)).isEqualTo(scores(second));
        for (int i = 0; i < first.cases().size(); i++) {
            assertThat(DiagnosticsEval.rules(first.cases().get(i).snapshot())).as(first.cases().get(i).id())
                    .isEqualTo(DiagnosticsEval.rules(second.cases().get(i).snapshot()));
        }
    }
}
