package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.Cluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.ConnectionTest;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaGateway;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ClusterInfo;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import org.springframework.stereotype.Service;

@Service
public class ConnectionService {

    private static final int MAX_ERROR = 300;

    private final ClusterService clusters;
    private final KafkaGateway gateway;
    private final StreamcoreProperties properties;

    public ConnectionService(ClusterService clusters, KafkaGateway gateway, StreamcoreProperties properties) {
        this.clusters = clusters;
        this.gateway = gateway;
        this.properties = properties;
    }

    public ConnectionTest test(String ws, String clusterId) {
        Cluster cluster = clusters.get(ws, clusterId);
        long start = System.nanoTime();
        try (KafkaSession session = gateway.open(cluster.bootstrapServers())) {
            ClusterInfo info = session.describeCluster(properties.kafka().connectionTestTimeoutMs());
            return new ConnectionTest(true, elapsedMs(start), info.clusterId(), info.brokerCount(), info.controllerId(), null);
        } catch (RuntimeException e) {
            return new ConnectionTest(false, elapsedMs(start), null, null, null, shortError(e));
        }
    }

    static String shortError(Throwable e) {
        String text = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        text = text.replaceAll("[\\r\\n\\t]+", " ");
        return text.length() > MAX_ERROR ? text.substring(0, MAX_ERROR) : text;
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
