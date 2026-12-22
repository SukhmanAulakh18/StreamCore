package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import java.util.Map;
import java.util.UUID;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.Cluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.ConnectionTest;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaGateway;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ClusterInfo;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class ConnectionService {

    private static final Logger log = LoggerFactory.getLogger(ConnectionService.class);
    private static final int MAX_ERROR = 300;

    private final ClusterService clusters;
    private final KafkaGateway gateway;
    private final StreamcoreProperties properties;
    private final WorkspaceTx tx;
    private final AuditLog audit;

    public ConnectionService(ClusterService clusters, KafkaGateway gateway, StreamcoreProperties properties,
            WorkspaceTx tx, AuditLog audit) {
        this.tx = tx;
        this.audit = audit;
        this.clusters = clusters;
        this.gateway = gateway;
        this.properties = properties;
    }

    public ConnectionTest test(UUID ws, String clusterId) {
        Cluster cluster = clusters.get(ws, clusterId);
        long start = System.nanoTime();
        ConnectionTest result;
        try (KafkaSession session = gateway.open(clusters.connection(ws, clusterId))) {
            ClusterInfo info = session.describeCluster(properties.kafka().connectionTestTimeoutMs());
            result = new ConnectionTest(true, elapsedMs(start), info.clusterId(), info.brokerCount(), info.controllerId(), null);
        } catch (RuntimeException e) {
            // The client's own message can name hosts and internals; the caller gets a fixed text, the log the detail.
            log.warn("Connection test of cluster {} failed: {}", clusterId, shortError(e));
            result = new ConnectionTest(false, elapsedMs(start), null, null, null, publicMessage(e));
        }
        boolean ok = result.ok();
        tx.inWorkspace(ws, () -> audit.append(ws, "cluster.connection_tested", cluster.id().toString(), Map.of("ok", ok)));
        return result;
    }

    /** A fixed message for the caller: authentication failed, timed out, or could not connect. */
    public static String publicMessage(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.apache.kafka.common.errors.AuthenticationException
                    || t instanceof org.apache.kafka.common.errors.AuthorizationException) {
                return "Authentication failed.";
            }
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.apache.kafka.common.errors.TimeoutException || t instanceof java.util.concurrent.TimeoutException) {
                return "The connection timed out.";
            }
        }
        return "Could not connect to the cluster.";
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
