package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import com.fasterxml.jackson.annotation.JsonProperty;

public record ClusterUpdate(
        String name, String bootstrapServers, String securityProtocol, ClusterCredentials credentials,
        Boolean clearCredentials,
        @JsonProperty("isSandbox") Boolean isSandbox) {}
