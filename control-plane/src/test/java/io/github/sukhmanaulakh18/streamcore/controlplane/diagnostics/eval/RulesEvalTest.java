package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The CI gate: the rules must score at least what {@code v1/rules-baseline.json} records. */
class RulesEvalTest {

    private static final double ROUNDING = 1e-9;

    private static List<DiagnosticsEval.CaseScore> scores(EvalCases.CaseSet set) {
        return set.cases().stream().map(c -> DiagnosticsEval.score(c, DiagnosticsEval.rules(c.snapshot()))).toList();
    }

    @Test
    void rulesScoreAtLeastTheCommittedBaseline() throws IOException {
        EvalCases.CaseSet set = EvalCases.v1();
        List<DiagnosticsEval.CaseScore> scores = scores(set);
        Map<String, DiagnosticsEval.Aggregate> aggregates = DiagnosticsEval.aggregate(scores);
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("system", "rules");
        header.put("caseSet", set.version());
        header.put("thresholds", "defaults");
        EvalReports.write(Path.of("build", "diagnostics-eval"), "rules-v1", "Rules evaluation", header, scores,
                aggregates);

        JsonNode baseline;
        try (InputStream in = getClass().getResourceAsStream("/diagnostics-eval/v1/rules-baseline.json")) {
            baseline = JsonMapper.builder().build().readTree(in.readAllBytes());
        }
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
    }

    private static double at(JsonNode baseline, String metric) {
        return baseline.get(metric).asDouble() - ROUNDING;
    }

    @Test
    void theRulesGiveTheSameResultTwice() {
        EvalCases.CaseSet first = EvalCases.v1();
        EvalCases.CaseSet second = EvalCases.v1();

        assertThat(scores(first)).isEqualTo(scores(second));
        for (int i = 0; i < first.cases().size(); i++) {
            assertThat(DiagnosticsEval.rules(first.cases().get(i).snapshot())).as(first.cases().get(i).id())
                    .isEqualTo(DiagnosticsEval.rules(second.cases().get(i).snapshot()));
        }
    }
}
