package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.UUID;

/** {@code credentialSummary} is null when the cluster has no stored credentials; it never holds a secret. */
public record Cluster(
        UUID id, String name, String bootstrapServers, String securityProtocol, CredentialSummary credentialSummary,
        @JsonProperty("isSandbox") boolean isSandbox, Instant createdAt, Instant updatedAt) {

    Cluster withSummary(CredentialSummary summary) {
        return new Cluster(id, name, bootstrapServers, securityProtocol, summary, isSandbox, createdAt, updatedAt);
    }
}
