package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

public record ClusterUpdate(
        String name, String bootstrapServers, String securityProtocol, ClusterCredentials credentials,
        Boolean clearCredentials) {}
