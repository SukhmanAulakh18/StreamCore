package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

/** {@code credentials} is accepted only to be rejected with a clear 400 until milestone 4.2. */
public record ClusterCreate(String name, String bootstrapServers, String securityProtocol, Object credentials) {}
