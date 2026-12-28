package io.github.sukhmanaulakh18.streamcore.controlplane.audit;

import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * {@code targetLabel} is resolved when the event is read (see {@link AuditTargets}); it is not stored and not hashed.
 */
public record AuditEvent(
        long id, Instant at, String actorType, UUID actorId, String actorLabel, String action, String target,
        JsonNode details, String targetLabel) {

    AuditEvent withTargetLabel(String label) {
        return new AuditEvent(id, at, actorType, actorId, actorLabel, action, target, details, label);
    }
}
