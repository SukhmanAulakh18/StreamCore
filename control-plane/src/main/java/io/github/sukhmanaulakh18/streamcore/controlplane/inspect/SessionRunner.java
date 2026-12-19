package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import java.util.UUID;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.Cluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaGateway;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/** Looks up a cluster in its workspace and runs one piece of work against it with a short-lived session. */
@Component
public class SessionRunner {

    private final ClusterService clusters;
    private final KafkaGateway gateway;

    public SessionRunner(ClusterService clusters, KafkaGateway gateway) {
        this.clusters = clusters;
        this.gateway = gateway;
    }

    public <T> T run(UUID ws, String clusterId, Function<KafkaSession, T> work) {
        Cluster cluster = clusters.get(ws, clusterId);
        try (KafkaSession session = gateway.open(cluster.bootstrapServers())) {
            return work.apply(session);
        }
    }
}
