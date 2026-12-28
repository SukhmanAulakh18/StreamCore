package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Runbook precision and recall (docs/diagnostics/evaluation.md) on a set small enough to count by hand. */
class RunbookMetricTest {

    private static final EvalCases.CaseSet SET = EvalCases.v2();

    private static DiagnosticsEval.CaseScore score(String id, String status, String runbook) {
        EvalCases.Case c = SET.cases().stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow();
        return DiagnosticsEval.score(c, new DiagnosticsEval.Outcome(status, null, List.of(), runbook, Set.of(), 0, 0,
                List.of(), List.of()));
    }

    @Test
    void precisionIsOverCitedRunbooksAndRecallOverExpectedOnes() {
        List<DiagnosticsEval.CaseScore> scores = List.of(
                score("single-lag-growing", "OK", "consumer-lag-growing"),  // right
                score("single-dlq-inflow", "OK", "rebalancing"),            // wrong
                score("single-rebalancing", "OK", null),                    // missed
                score("healthy-quiet", "OK", "stuck-consumer"),             // cited where none is expected
                score("healthy-near-skew", "OK", null));                    // counts for neither

        DiagnosticsEval.Aggregate overall = DiagnosticsEval.aggregate(scores).get("overall");

        assertThat(overall.runbookPrecision()).isEqualTo(1.0 / 3);
        assertThat(overall.runbookRecall()).isEqualTo(1.0 / 3);
        assertThat(DiagnosticsEval.aggregate(scores.subList(4, 5)).get("overall").runbookPrecision()).isNull();
        assertThat(score("single-lag-growing", "REFUSED", null).runbookRecall()).isZero();
    }
}
