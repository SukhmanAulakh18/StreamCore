package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import java.time.Instant;
import java.util.UUID;

public record Cluster(
        UUID id, String name, String bootstrapServers, String securityProtocol, Instant createdAt, Instant updatedAt) {}
