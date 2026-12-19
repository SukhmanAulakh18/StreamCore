package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

public record ClusterCreate(String name, String bootstrapServers, String securityProtocol, ClusterCredentials credentials) {}
