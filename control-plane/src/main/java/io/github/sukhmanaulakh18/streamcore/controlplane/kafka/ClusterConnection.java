package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterCredentials;

/** Everything needed to open a client: decrypted credentials exist only here, in memory, for one session. */
public record ClusterConnection(String bootstrapServers, String securityProtocol, ClusterCredentials credentials) {

    public static ClusterConnection plaintext(String bootstrapServers) {
        return new ClusterConnection(bootstrapServers, "PLAINTEXT", null);
    }

    @Override
    public String toString() {
        return "ClusterConnection[" + bootstrapServers + ", " + securityProtocol + ", credentials=***]";
    }
}
