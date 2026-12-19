package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

/** {@code credentials} and {@code clearCredentials} are accepted only to be rejected until milestone 4.2. */
public record ClusterUpdate(
        String name, String bootstrapServers, String securityProtocol, Object credentials, Boolean clearCredentials) {}
