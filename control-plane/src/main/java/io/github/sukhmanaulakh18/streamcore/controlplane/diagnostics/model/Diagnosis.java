package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import java.util.List;

/**
 * The model's validated answer: unverified text whose evidence references all exist in the snapshot. {@code runbook}
 * is one of {@link CauseCategory#RUNBOOKS}, or null. At most one of {@code proposal} and {@code proposalDropped}
 * (why a proposal was refused, a fixed code) is set.
 */
public record Diagnosis(
        List<Hypothesis> hypotheses, String summary, String runbook, int droppedEvidence, Proposal proposal,
        String proposalDropped) {

    /**
     * {@code category} is one of {@link CauseCategory#ALL}, or null if the model gave none (or the report predates it).
     * {@code unsupported} means no evidence reference survived validation.
     */
    public record Hypothesis(
            String cause, String category, String confidence, List<EvidenceRef> evidence, String explanation, int droppedEvidence,
            boolean unsupported) {}

    /** {@code kind} as in a rule finding: topic, partition, group or group-partition; other fields are null. */
    public record EvidenceRef(String kind, String topic, Integer partition, String group) {}
}
