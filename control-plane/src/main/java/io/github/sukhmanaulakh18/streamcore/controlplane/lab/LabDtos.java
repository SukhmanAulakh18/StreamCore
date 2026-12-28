package io.github.sukhmanaulakh18.streamcore.controlplane.lab;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
import io.github.sukhmanaulakh18.streamcore.lab.Experiment;
import io.github.sukhmanaulakh18.streamcore.lab.ExperimentCatalog.SampleBugInfo;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The JSON shapes of the lab operations (docs/api/openapi.yaml). */
public final class LabDtos {
    private LabDtos() {}

    /** LabRunCreate. Unknown properties are rejected by the Jackson setting (additionalProperties: false). */
    public record Create(String experiment, String clusterId, Map<String, Object> config, List<String> sampleBugs) {}

    /** LabRun; {@code progress} and {@code error} are optional additions to the contract (0.5.1). */
    public record Run(
            UUID id, String experiment, UUID clusterId, List<String> sampleBugs, String status, UserView startedBy,
            Instant startedAt, Instant finishedAt, Map<String, Object> report, String progress, String error) {
        Run withoutReport() {
            return new Run(id, experiment, clusterId, sampleBugs, status, startedBy, startedAt, finishedAt, null,
                    progress, error);
        }
    }

    /** {@code unavailable} maps an experiment id to why it cannot be started on this installation right now. */
    public record Catalogue(List<Experiment> items, List<SampleBugInfo> sampleBugs, Map<String, String> unavailable) {}
}
