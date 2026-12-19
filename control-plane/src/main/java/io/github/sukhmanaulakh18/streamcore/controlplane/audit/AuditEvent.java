package io.github.sukhmanaulakh18.streamcore.controlplane.audit;

import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public record AuditEvent(
        long id, Instant at, String actorType, UUID actorId, String actorLabel, String action, String target,
        JsonNode details) {}
