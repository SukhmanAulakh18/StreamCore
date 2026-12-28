package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

import java.util.Map;

/**
 * The one change to a cluster's metadata StreamCore makes (ADR-0032). Kept apart from {@link KafkaGateway}, which
 * stays read-only, so code that inspects a cluster cannot reach it.
 */
public interface TopicCreator {

    /**
     * Returns once the cluster has created the topic. Failures are unchecked
     * {@link org.apache.kafka.common.KafkaException}s, {@code TopicExistsException} among them.
     */
    void create(ClusterConnection connection, String name, int partitions, short replicationFactor,
            Map<String, String> configs);
}
