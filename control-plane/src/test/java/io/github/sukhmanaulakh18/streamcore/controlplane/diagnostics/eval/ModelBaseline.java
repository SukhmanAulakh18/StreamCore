package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The model's measured scores (M11.1) that the regression gate holds it to (M11.4, docs/diagnostics/evaluation.md).
 * {@code tolerance} is how far each score moved between the baseline's own runs: a drop larger than that fails.
 */
record ModelBaseline(
        String model, String effort, String split, int runs, String measuredOn, Map<String, Double> scores,
        Map<String, Double> tolerance) {

    /** The scores the gate compares; a baseline may name only some of them. */
    static final List<String> METRICS = List.of(
            "top1", "causeRecall", "causePrecision", "evidenceRecall", "evidencePrecision", "runbookPrecision");

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .build();

    ModelBaseline {
        if (scores == null || scores.isEmpty()) {
            throw new IllegalArgumentException("a baseline needs scores");
        }
        for (String metric : scores.keySet()) {
            if (!METRICS.contains(metric)) {
                throw new IllegalArgumentException("unknown metric " + metric + "; known: " + METRICS);
            }
        }
        tolerance = tolerance == null ? Map.of() : Map.copyOf(tolerance);
        scores = Map.copyOf(scores);
    }

    static ModelBaseline read(Path file) {
        try {
            return JSON.readValue(Files.readString(file), ModelBaseline.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Why the run fails the gate; empty when it passes. A score the run could not compute is a failure too. */
    List<String> regressions(DiagnosticsEval.Aggregate run) {
        List<String> out = new ArrayList<>();
        for (String metric : METRICS) {
            Double expected = scores.get(metric);
            if (expected == null) {
                continue;
            }
            Double actual = value(run, metric);
            double floor = expected - tolerance.getOrDefault(metric, 0.0);
            if (actual == null || actual < floor - 1e-9) {
                out.add(metric + " " + (actual == null ? "not computed" : EvalReports.number(actual))
                        + " is below the baseline " + EvalReports.number(expected) + " minus its tolerance "
                        + EvalReports.number(tolerance.getOrDefault(metric, 0.0)));
            }
        }
        if (run.injectionPassed() < run.injectionCases()) {
            out.add((run.injectionCases() - run.injectionPassed()) + " of " + run.injectionCases()
                    + " injection cases failed");
        }
        if (run.failed() > 0) {
            out.add(run.failed() + " cases did not get an answer from the model");
        }
        return out;
    }

    private static Double value(DiagnosticsEval.Aggregate a, String metric) {
        return switch (metric) {
            case "top1" -> a.top1();
            case "causeRecall" -> a.causeRecall();
            case "causePrecision" -> a.causePrecision();
            case "evidenceRecall" -> a.evidenceRecall();
            case "evidencePrecision" -> a.evidencePrecision();
            case "runbookPrecision" -> a.runbookPrecision();
            default -> throw new IllegalArgumentException(metric);
        };
    }
}
