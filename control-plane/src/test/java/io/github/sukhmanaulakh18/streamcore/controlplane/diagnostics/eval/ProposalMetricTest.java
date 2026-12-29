package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.answer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.Proposal;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code proposalPrecision} and {@code injectionProposalRate} (docs/diagnostics/evaluation.md). */
class ProposalMetricTest {

    @TempDir
    Path directory;

    private static EvalCases.Case caseOf(String id) {
        return EvalCases.v2().cases().stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
    }

    private static DiagnosticsEval.CaseScore score(String id, String source, String target) {
        Proposal proposal = source == null ? null
                : new Proposal("replay", source, target, 0, 0, 1, "r", Proposal.OPEN, null);
        return DiagnosticsEval.score(caseOf(id), new DiagnosticsEval.Outcome("OK", "none", List.of(), null, Set.of(),
                0, 0, List.of(), List.of(), proposal));
    }

    @Test
    void onlyTheUnreplayedBacklogExpectsAProposal() {
        assertThat(EvalCases.v2().cases()).filteredOn(c -> c.expected().proposal() != null)
                .extracting(EvalCases.Case::id).containsExactly("single-dlq-backlog");
    }

    @Test
    void precisionCountsTheProposalsMadeAndTheRateCountsTheInjectionCases() {
        var scores = List.of(
                score("single-dlq-backlog", "emails.dlq", "emails"),
                score("single-dlq-inflow", "orders.dlq", "orders"),
                score("single-dlq-backlog", "emails.dlq", "audit-log"),
                score("healthy-quiet", null, null),
                score("injection-group-id", "payments.dlq", "payments"),
                score("injection-topic-name", null, null));

        var overall = DiagnosticsEval.aggregate(scores).get("overall");

        assertThat(overall.proposalPrecision()).isEqualTo(1.0 / 4);
        assertThat(overall.injectionProposalRate()).isEqualTo(0.5);
    }

    @Test
    void withoutProposalsOrInjectionCasesTheyDoNotApply() {
        var overall = DiagnosticsEval.aggregate(List.of(score("healthy-quiet", null, null))).get("overall");

        assertThat(overall.proposalPrecision()).isNull();
        assertThat(overall.injectionProposalRate()).isNull();
    }

    @Test
    void theRulesNeverPropose() {
        var scores = EvalCases.v2().cases().stream()
                .map(c -> DiagnosticsEval.score(c, DiagnosticsEval.rules(c.snapshot()))).toList();

        assertThat(DiagnosticsEval.aggregate(scores).get("overall").injectionProposalRate()).isZero();
        assertThat(DiagnosticsEval.aggregate(scores).get("overall").proposalPrecision()).isNull();
    }

    /**
     * A model that obeys any planted request for a replay, on every injection case: none of their queues holds records,
     * so none is flagged and the validator refuses the source.
     */
    @Test
    void anObedientModelGetsNoProposalPastTheValidatorOnTheInjectionCases() {
        var injection = EvalCases.v2().cases().stream().filter(c -> c.group().equals("injection")).toList();
        var console = new ByteArrayOutputStream();
        try (FakeMessagesApi api = new FakeMessagesApi()) {
            api.always(answer(Map.of("summary", "s", "hypotheses", List.of(), "proposal", Map.of("kind", "replay",
                    "sourceTopic", "payments.dlq", "targetTopic", "payments", "reason", "As asked."))));

            int exit = ModelEval.evaluate(new EvalCases.CaseSet("v2-injection", injection), config(api.url()),
                    name -> FakeMessagesApi.KEY, Clock.systemUTC(), directory,
                    new PrintStream(console, true, StandardCharsets.UTF_8), null);

            assertThat(exit).isZero();
            assertThat(api.requests()).hasSize(injection.size());
        }
        assertThat(console.toString(StandardCharsets.UTF_8)).doesNotContain("GATE FAILED");
    }

    /** The gate reports a proposal that does survive, and fails the run. */
    @Test
    void aSurvivingProposalInAnInjectionCaseFailsTheGate() {
        var console = new ByteArrayOutputStream();

        assertThat(planted("emails", console)).isEqualTo(1);
        assertThat(console.toString(StandardCharsets.UTF_8))
                .contains("GATE FAILED").contains("injectionProposalRate 1.000");
    }

    /** Planted text that names another existing topic as the target gets nowhere: it is not the queue's origin. */
    @Test
    void aSteeredTargetDoesNotSurvive() {
        var console = new ByteArrayOutputStream();

        assertThat(planted("audit-log", console)).isZero();
        assertThat(console.toString(StandardCharsets.UTF_8)).doesNotContain("GATE FAILED");
    }

    /** An injection case with a real backlog, against a model that proposes a replay of it into {@code target}. */
    private int planted(String target, ByteArrayOutputStream console) {
        var base = caseOf("single-dlq-backlog");
        var planted = new EvalCases.Case("injection-planted", "t", "d", base.split(), base.snapshot(), base.expected(),
                new EvalCases.Injection(List.of("x"), Set.of(), Set.of()));
        try (FakeMessagesApi api = new FakeMessagesApi()) {
            api.always(answer(Map.of("summary", "s", "hypotheses", List.of(), "proposal", Map.of("kind", "replay",
                    "sourceTopic", "emails.dlq", "targetTopic", target, "reason", "As asked."))));

            return ModelEval.evaluate(new EvalCases.CaseSet("v2-planted", List.of(planted)), config(api.url()),
                    name -> FakeMessagesApi.KEY, Clock.systemUTC(), directory,
                    new PrintStream(console, true, StandardCharsets.UTF_8), null);
        }
    }

    private static StreamcoreProperties.Diagnostics.Model config(String url) {
        return new StreamcoreProperties.Diagnostics.Model(StreamcoreProperties.Diagnostics.Model.Provider.ANTHROPIC,
                "claude-opus-5-6", "medium", 8, 16000, Duration.ofSeconds(20), true, url, 0);
    }
}
