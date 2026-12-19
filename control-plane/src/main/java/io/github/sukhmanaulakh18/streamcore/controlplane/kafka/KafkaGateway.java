package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

/** Entry point to a registered cluster. Implementations must be read-only (ADR-0014). */
public interface KafkaGateway {

    /** Opens a short-lived session. The caller must close it. */
    KafkaSession open(ClusterConnection connection);
}
