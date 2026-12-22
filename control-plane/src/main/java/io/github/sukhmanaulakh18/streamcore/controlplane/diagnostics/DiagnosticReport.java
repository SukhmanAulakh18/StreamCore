package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.Diagnosis;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.ModelResult;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A stored report. {@code snapshot} is null unless the status is DONE; {@code error} is set only when FAILED. */
public record DiagnosticReport(
        UUID id, UUID workspaceId, UUID clusterId, String status, Instant startedAt, Instant finishedAt,
        String startedBy, DiagnosticSnapshot snapshot, List<Finding> findings, ModelSection model, String error) {

    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";

    /**
     * The optional model's part of a report (ADR-0023). {@code used} is true only for a validated answer;
     * {@code reason} says why not. Its text is model-generated and unverified. Reports stored before M8.2 hold only
     * {@code used} and {@code reason}.
     */
    public record ModelSection(
            boolean used, String reason, ModelResult.Status status, String provider, String model,
            String requestedModel, Integer turns, Integer toolCalls, Long inputTokens, Long outputTokens,
            String stopReason, List<Diagnosis.Hypothesis> hypotheses, String summary, Integer droppedEvidence,
            String error) {

        public ModelSection {
            status = status == null ? ModelResult.Status.SKIPPED : status;
            hypotheses = hypotheses == null ? List.of() : hypotheses;
        }

        static ModelSection skipped(String reason) {
            return new ModelSection(false, reason, null, null, null, null, null, null, null, null, null, null, null,
                    null, null);
        }

        static ModelSection of(ModelResult r) {
            if (r.status() == ModelResult.Status.SKIPPED) {
                return skipped("no model configured");
            }
            Diagnosis d = r.status() == ModelResult.Status.OK ? r.diagnosis() : null;
            return new ModelSection(d != null, r.error(), r.status(), r.provider(), r.model(), r.requestedModel(),
                    r.turns(), r.toolCalls(), r.inputTokens(), r.outputTokens(), r.stopReason(),
                    d == null ? null : d.hypotheses(), d == null ? null : d.summary(),
                    d == null ? null : d.droppedEvidence(), r.error());
        }
    }

    public record Counts(int critical, int warning, int info) {}

    /** What the list and the start response return: no snapshot, findings only counted. */
    public record Summary(
            UUID id, UUID clusterId, String status, Instant startedAt, Instant finishedAt, String startedBy,
            Counts counts, String error) {}

    Summary summary() {
        return new Summary(id, clusterId, status, startedAt, finishedAt, startedBy, count(findings), error);
    }

    static Counts count(List<Finding> findings) {
        int[] n = new int[Finding.Severity.values().length];
        findings.forEach(f -> n[f.severity().ordinal()]++);
        return new Counts(n[0], n[1], n[2]);
    }
}
