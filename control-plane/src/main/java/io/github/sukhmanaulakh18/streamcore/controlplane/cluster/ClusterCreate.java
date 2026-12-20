package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import com.fasterxml.jackson.annotation.JsonProperty;

public record ClusterCreate(String name, String bootstrapServers, String securityProtocol, ClusterCredentials credentials,
        @JsonProperty("isSandbox") Boolean isSandbox) {}
