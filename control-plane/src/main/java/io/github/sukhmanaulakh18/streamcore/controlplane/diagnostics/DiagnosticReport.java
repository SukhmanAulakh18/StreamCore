package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.Diagnosis;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.ModelResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.Proposal;
import java.math.BigDecimal;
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
     * {@code used} and {@code reason}; those stored before M11.3 have null effort, cache tokens, latency and cost.
     */
    public record ModelSection(
            boolean used, String reason, ModelResult.Status status, String provider, String model,
            String requestedModel, String effort, Integer turns, Integer toolCalls, Long inputTokens,
            Long outputTokens, Long cacheCreationInputTokens, Long cacheReadInputTokens, String stopReason,
            Long latencyMs, BigDecimal estimatedCostUsd, List<Diagnosis.Hypothesis> hypotheses, String summary,
            Integer droppedEvidence, String runbook, String error, Proposal proposal, String proposalDropped) {

        public ModelSection {
            status = status == null ? ModelResult.Status.SKIPPED : status;
            hypotheses = hypotheses == null ? List.of() : hypotheses;
        }

        static ModelSection skipped(String reason) {
            return notRun(reason, null);
        }

        static ModelSection overBudget() {
            return notRun("the workspace's daily model token budget is used up; the findings are from the rules only",
                    ModelResult.Status.SKIPPED_BUDGET);
        }

        static ModelSection failed(String error) {
            return new ModelSection(false, error, ModelResult.Status.FAILED, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, error, null, null);
        }

        private static ModelSection notRun(String reason, ModelResult.Status status) {
            return new ModelSection(false, reason, status, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null);
        }

        static ModelSection of(ModelResult r) {
            if (r.status() == ModelResult.Status.SKIPPED) {
                return skipped("no model configured");
            }
            Diagnosis d = r.status() == ModelResult.Status.OK ? r.diagnosis() : null;
            return new ModelSection(d != null, r.error(), r.status(), r.provider(), r.model(), r.requestedModel(),
                    r.effort(), r.turns(), r.toolCalls(), r.inputTokens(), r.outputTokens(),
                    r.cacheCreationInputTokens(), r.cacheReadInputTokens(), r.stopReason(), r.latencyMs(),
                    r.estimatedCostUsd(), d == null ? null : d.hypotheses(), d == null ? null : d.summary(),
                    d == null ? null : d.droppedEvidence(), d == null ? null : d.runbook(), r.error(),
                    d == null ? null : d.proposal(), d == null ? null : d.proposalDropped());
        }

        /**
         * The workspace's rules for a proposal (ADR-0028), applied before the report is stored: none unless the
         * workspace enables them, and none into a production cluster unless it requires a second approver.
         */
        ModelSection underPolicy(boolean enabled, boolean targetSandbox, boolean secondApprover) {
            if (proposal == null && proposalDropped == null) {
                return this;
            }
            if (!enabled) {
                return withoutProposal("disabled");
            }
            if (proposal != null && !targetSandbox && !secondApprover) {
                return withoutProposal("needs_second_approver");
            }
            return this;
        }

        private ModelSection withoutProposal(String code) {
            return new ModelSection(used, reason, status, provider, model, requestedModel, effort, turns, toolCalls,
                    inputTokens, outputTokens, cacheCreationInputTokens, cacheReadInputTokens, stopReason, latencyMs,
                    estimatedCostUsd, hypotheses, summary, droppedEvidence, runbook, error, null, code);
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
