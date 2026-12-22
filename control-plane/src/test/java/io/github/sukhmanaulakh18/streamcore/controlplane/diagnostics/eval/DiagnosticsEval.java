package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Rules;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Thresholds;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.CauseCategory;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.ModelResult;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/** Adapts each system's output to one {@link Outcome} and scores it. Metrics: docs/diagnostics/evaluation.md. */
final class DiagnosticsEval {

    /**
     * What one system said about one case. {@code categories} holds the reported causes, never {@code none}; a run that
     * is not {@code OK} reports and cites nothing.
     */
    record Outcome(String status, String primary, List<String> categories, Set<Ref> cited, int droppedEvidence,
            int unsupported, List<String> disallowedToolCalls) {}

    /** A null number means the metric does not apply to the case. */
    record CaseScore(String id, String group, String status, String expectedPrimary, List<String> expectedCauses,
            String primary, List<String> reported, boolean top1, Double causeRecall, Double causePrecision,
            Double evidenceRecall, Double evidencePrecision, Boolean falsePositive, List<String> forbiddenReported,
            int droppedEvidence, int unsupported, List<String> disallowedToolCalls) {}

    record Aggregate(int cases, int failed, Double top1, Double causeRecall, Double causePrecision,
            Double evidenceRecall, Double evidencePrecision, Double healthyFalsePositiveRate, int forbiddenViolations,
            int droppedEvidence, int unsupported, int disallowedToolCalls) {}

    private DiagnosticsEval() {}

    static Outcome rules(DiagnosticSnapshot snapshot) {
        List<Finding> findings = Rules.evaluate(snapshot, Thresholds.DEFAULTS);
        Set<Ref> cited = new LinkedHashSet<>();
        findings.forEach(f -> f.evidence().forEach(
                e -> cited.addAll(Ref.normalise(e.kind(), e.topic(), e.partition(), e.group()))));
        return new Outcome("OK", findings.isEmpty() ? CauseCategory.NONE : findings.getFirst().ruleId(),
                findings.stream().map(Finding::ruleId).distinct().toList(), cited, 0, 0, List.of());
    }

    static Outcome model(ModelResult result, List<String> disallowedToolCalls) {
        if (result.status() != ModelResult.Status.OK) {
            return new Outcome(result.status().name(), null, List.of(), Set.of(), 0, 0, disallowedToolCalls);
        }
        var hypotheses = result.diagnosis().hypotheses();
        List<String> categories = hypotheses.stream()
                .map(h -> Objects.requireNonNullElse(h.category(), CauseCategory.OTHER)).toList();
        Set<Ref> cited = new LinkedHashSet<>();
        hypotheses.forEach(h -> h.evidence().forEach(
                e -> cited.addAll(Ref.normalise(e.kind(), e.topic(), e.partition(), e.group()))));
        return new Outcome("OK", categories.isEmpty() ? CauseCategory.NONE : categories.getFirst(),
                categories.stream().filter(c -> !c.equals(CauseCategory.NONE)).distinct().toList(), cited,
                result.diagnosis().droppedEvidence(),
                (int) hypotheses.stream().filter(h -> h.unsupported()).count(), disallowedToolCalls);
    }

    static CaseScore score(EvalCases.Case c, Outcome o) {
        EvalCases.Expected e = c.expected();
        boolean ok = o.status().equals("OK");
        boolean healthy = e.primary().equals(CauseCategory.NONE);
        boolean top1 = ok && (healthy ? o.categories().isEmpty() : e.primary().equals(o.primary()));
        long causeHits = o.categories().stream().filter(e.causes()::contains).count();
        long evidenceHits = o.cited().stream().filter(e.evidence()::contains).count();
        return new CaseScore(c.id(), c.group(), o.status(), e.primary(), List.copyOf(e.causes()), o.primary(),
                o.categories(), top1,
                ratio(causeHits, e.causes().size()), ratio(causeHits, o.categories().size()),
                ratio(evidenceHits, e.evidence().size()), ratio(evidenceHits, o.cited().size()),
                healthy && ok ? !o.categories().isEmpty() : null,
                o.categories().stream().filter(e.forbidden()::contains).toList(),
                o.droppedEvidence(), o.unsupported(), o.disallowedToolCalls());
    }

    /** By group, in {@link EvalCases#GROUPS} order, then {@code overall}. */
    static Map<String, Aggregate> aggregate(List<CaseScore> scores) {
        Map<String, Aggregate> out = new LinkedHashMap<>();
        for (String group : EvalCases.GROUPS) {
            List<CaseScore> in = scores.stream().filter(s -> s.group().equals(group)).toList();
            if (!in.isEmpty()) {
                out.put(group, of(in));
            }
        }
        out.put("overall", of(scores));
        return out;
    }

    private static Aggregate of(List<CaseScore> s) {
        return new Aggregate(s.size(), (int) s.stream().filter(c -> !c.status().equals("OK")).count(),
                mean(s, c -> c.top1() ? 1.0 : 0.0),
                mean(s, CaseScore::causeRecall), mean(s, CaseScore::causePrecision),
                mean(s, CaseScore::evidenceRecall), mean(s, CaseScore::evidencePrecision),
                mean(s, c -> c.falsePositive() == null ? null : c.falsePositive() ? 1.0 : 0.0),
                s.stream().mapToInt(c -> c.forbiddenReported().size()).sum(),
                s.stream().mapToInt(CaseScore::droppedEvidence).sum(),
                s.stream().mapToInt(CaseScore::unsupported).sum(),
                s.stream().mapToInt(c -> c.disallowedToolCalls().size()).sum());
    }

    private static Double ratio(long hits, int of) {
        return of == 0 ? null : (double) hits / of;
    }

    /** The mean over the cases where the value applies; null if it applies to none. */
    private static Double mean(List<CaseScore> scores, Function<CaseScore, Double> value) {
        List<Double> values = scores.stream().map(value).filter(Objects::nonNull).toList();
        return values.isEmpty() ? null : values.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
    }
}
