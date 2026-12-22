package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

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

    /** Placeholder until the optional model of ADR-0023 (M8.2). */
    public record ModelSection(boolean used, String reason) {
        static final ModelSection NONE = new ModelSection(false, "no model configured");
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
