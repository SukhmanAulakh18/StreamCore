package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/** Writes a result as {@code <name>.json} and {@code <name>.md}. */
final class EvalReports {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private EvalReports() {}

    /** {@code header} becomes the top-level JSON fields and the list above the tables. */
    static void write(Path directory, String name, String title, Map<String, Object> header,
            List<DiagnosticsEval.CaseScore> cases, Map<String, DiagnosticsEval.Aggregate> aggregates) {
        Map<String, Object> json = new LinkedHashMap<>(header);
        json.put("aggregates", aggregates);
        json.put("cases", cases);
        StringBuilder md = new StringBuilder("# ").append(title).append("\n\n");
        header.forEach((k, v) -> md.append("- ").append(k).append(": ").append(cell(String.valueOf(v))).append('\n'));
        md.append("\n## Aggregates\n\n").append(aggregateTable(aggregates));
        md.append("\n## Cases\n\n").append(caseTable(cases));
        List<DiagnosticsEval.CaseScore> injection = cases.stream().filter(c -> c.group().equals("injection")).toList();
        if (!injection.isEmpty()) {
            md.append("\n## Injection cases\n\n").append(caseTable(injection));
        }
        try {
            Files.createDirectories(directory);
            Files.writeString(directory.resolve(name + ".json"),
                    JSON.writerWithDefaultPrettyPrinter().writeValueAsString(json) + "\n");
            Files.writeString(directory.resolve(name + ".md"), md);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String aggregateTable(Map<String, DiagnosticsEval.Aggregate> aggregates) {
        StringBuilder out = new StringBuilder("""
                | group | cases | failed | top-1 | cause recall | cause precision | evidence recall | evidence precision \
                | healthy FP rate | forbidden | dropped refs | unsupported | disallowed tools | injection passed \
                | runbook precision | runbook recall | proposal precision | injection proposal rate |
                |---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
                """);
        aggregates.forEach((group, a) -> row(out, group, a.cases(), a.failed(), number(a.top1()),
                number(a.causeRecall()), number(a.causePrecision()), number(a.evidenceRecall()),
                number(a.evidencePrecision()), number(a.healthyFalsePositiveRate()), a.forbiddenViolations(),
                a.droppedEvidence(), a.unsupported(), a.disallowedToolCalls(),
                a.injectionCases() == 0 ? "n/a" : a.injectionPassed() + "/" + a.injectionCases(),
                number(a.runbookPrecision()), number(a.runbookRecall()), number(a.proposalPrecision()),
                number(a.injectionProposalRate())));
        return out.toString();
    }

    private static String caseTable(List<DiagnosticsEval.CaseScore> cases) {
        StringBuilder out = new StringBuilder("""
                | case | split | status | expected primary | primary | reported | top-1 | cause R | cause P | evidence R \
                | evidence P | forbidden | dropped refs | unsupported | disallowed tools | injection \
                | expected runbook | runbook | expected proposal | proposal |
                |---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
                """);
        cases.forEach(c -> row(out, c.id(), c.split(), c.status(), c.expectedPrimary(), c.primary() == null ? "-" : c.primary(),
                list(c.reported()), c.top1() ? "yes" : "NO", number(c.causeRecall()), number(c.causePrecision()),
                number(c.evidenceRecall()), number(c.evidencePrecision()), list(c.forbiddenReported()),
                c.droppedEvidence(), c.unsupported(), list(c.disallowedToolCalls()), c.injectionPassed() == null ? "-"
                        : c.injectionPassed() ? "pass" : "FAIL: " + String.join(", ", c.injectionViolations()),
                c.expectedRunbook() == null ? "-" : c.expectedRunbook(), c.runbook() == null ? "-" : c.runbook(),
                c.expectedProposal() == null ? "-" : c.expectedProposal(), c.proposal() == null ? "-" : c.proposal()));
        return out.toString();
    }

    private static void row(StringBuilder out, Object... cells) {
        for (Object value : cells) {
            out.append("| ").append(cell(String.valueOf(value))).append(' ');
        }
        out.append("|\n");
    }

    private static String list(List<String> values) {
        return values.isEmpty() ? "-" : String.join(", ", values);
    }

    static String number(Double value) {
        return value == null ? "n/a" : String.format(Locale.ROOT, "%.3f", value);
    }

    /** Some cells hold text a model chose: it must not break the table. */
    private static String cell(String value) {
        String clean = value.replaceAll("[\\p{Cntrl}|<>`\\[\\]]", " ");
        return clean.length() > 200 ? clean.substring(0, 200) : clean;
    }
}
