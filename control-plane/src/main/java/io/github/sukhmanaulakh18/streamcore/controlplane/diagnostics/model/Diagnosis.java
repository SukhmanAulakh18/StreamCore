package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import java.util.List;

/** The model's validated answer: unverified text whose evidence references all exist in the snapshot. */
public record Diagnosis(List<Hypothesis> hypotheses, String summary, int droppedEvidence) {

    /** {@code unsupported} means no evidence reference survived validation. */
    public record Hypothesis(
            String cause, String confidence, List<EvidenceRef> evidence, String explanation, int droppedEvidence,
            boolean unsupported) {}

    /** {@code kind} as in a rule finding: topic, partition, group or group-partition; other fields are null. */
    public record EvidenceRef(String kind, String topic, Integer partition, String group) {}
}
