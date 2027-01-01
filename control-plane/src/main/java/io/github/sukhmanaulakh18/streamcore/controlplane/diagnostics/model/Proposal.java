package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import java.util.UUID;

/**
 * An action the model proposed and {@link DiagnosisValidator} accepted: model-generated and unverified. Nothing runs
 * from it; a person plans it as a replay or an offset reset, which is then approved like any other. A replay carries the
 * topics, partition and offsets of a replay plan request; an offset reset carries the group, the topic and the target
 * (ADR-0038). Fields of the other kind are null.
 */
public record Proposal(
        String kind,
        @JsonInclude(Include.NON_NULL) String sourceTopic, @JsonInclude(Include.NON_NULL) String targetTopic,
        @JsonInclude(Include.NON_NULL) Integer sourcePartition, @JsonInclude(Include.NON_NULL) Long fromOffset,
        @JsonInclude(Include.NON_NULL) Long toOffset, String reason, String status, UUID replayId,
        @JsonInclude(Include.NON_NULL) String group, @JsonInclude(Include.NON_NULL) String topic,
        @JsonInclude(Include.NON_NULL) String offsetTarget, @JsonInclude(Include.NON_NULL) String timestamp,
        @JsonInclude(Include.NON_NULL) Long shift, @JsonInclude(Include.NON_NULL) UUID offsetResetId) {

    public static final String REPLAY = "replay";
    public static final String OFFSET_RESET = "offset-reset";

    public static final String OPEN = "open";
    public static final String PLANNED = "planned";
    public static final String DISMISSED = "dismissed";

    /** A replay proposal. */
    public Proposal(String kind, String sourceTopic, String targetTopic, int sourcePartition, long fromOffset,
            long toOffset, String reason, String status, UUID replayId) {
        this(kind, sourceTopic, targetTopic, sourcePartition, fromOffset, toOffset, reason, status, replayId, null,
                null, null, null, null, null);
    }

    public static Proposal offsetReset(String group, String topic, String offsetTarget, String timestamp, Long shift,
            String reason) {
        return new Proposal(OFFSET_RESET, null, null, null, null, null, reason, OPEN, null, group, topic, offsetTarget,
                timestamp, shift, null);
    }
}
