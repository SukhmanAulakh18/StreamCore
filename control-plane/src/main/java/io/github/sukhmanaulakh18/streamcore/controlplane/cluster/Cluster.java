package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import java.time.Instant;
import java.util.UUID;

/** {@code credentialSummary} is always null until cluster credentials are supported (milestone 4.2). */
public record Cluster(
        UUID id, String name, String bootstrapServers, String securityProtocol, Object credentialSummary,
        Instant createdAt, Instant updatedAt) {}
