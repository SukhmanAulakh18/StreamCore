package io.github.sukhmanaulakh18.streamcore.lab;

import java.util.List;
import java.util.Map;

/** Serialises to the {@code LabReport} schema of the API contract (exactly its seven fields). */
public record LabReport(Map<String, Object> environment, Map<String, Object> config, Map<String, Object> baseline,
        Map<String, Object> fault, List<InvariantResult> invariants, String limitHit, String cleanup) {

    /** {@code passed} when every invariant passed, else {@code failed}. Not part of the JSON. */
    public String status() {
        return invariants.stream().allMatch(InvariantResult::passed) ? "passed" : "failed";
    }

    public InvariantResult invariant(Invariant i) {
        return invariants.stream().filter(r -> r.invariant().equals(i.id())).findFirst().orElse(null);
    }
}
