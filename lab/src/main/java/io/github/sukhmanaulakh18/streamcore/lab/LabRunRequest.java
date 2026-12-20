package io.github.sukhmanaulakh18.streamcore.lab;

import io.github.sukhmanaulakh18.streamcore.labsample.SampleBug;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * @param runId      a UUID naming the run's topics and table; use {@link RunIds#newRunId()} when the caller has none
 * @param config     overrides of the experiment defaults, within its limits
 * @param bugs       seeded bugs to turn on in the sample consumer
 */
public record LabRunRequest(UUID runId, ExperimentId experiment, Map<String, Object> config, Set<SampleBug> bugs) {

    public LabRunRequest {
        config = Map.copyOf(config);
        bugs = Set.copyOf(bugs);
    }

    public static LabRunRequest of(ExperimentId experiment, Map<String, Object> config, Set<SampleBug> bugs) {
        return new LabRunRequest(RunIds.newRunId(), experiment, config, bugs);
    }
}
