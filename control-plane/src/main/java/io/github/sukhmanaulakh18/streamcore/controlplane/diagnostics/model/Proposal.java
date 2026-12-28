package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import java.util.UUID;

/**
 * An action the model proposed and {@link DiagnosisValidator} accepted: model-generated and unverified. Nothing runs
 * from it; a person plans it as a replay, which is then approved like any other. The partition and offsets are the
 * fields of a replay plan request.
 */
public record Proposal(
        String kind, String sourceTopic, String targetTopic, int sourcePartition, long fromOffset, long toOffset,
        String reason, String status, UUID replayId) {

    public static final String REPLAY = "replay";

    public static final String OPEN = "open";
    public static final String PLANNED = "planned";
    public static final String DISMISSED = "dismissed";
}
