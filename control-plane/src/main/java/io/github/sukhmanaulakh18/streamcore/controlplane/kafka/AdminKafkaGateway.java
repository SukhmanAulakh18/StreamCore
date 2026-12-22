package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import org.springframework.stereotype.Component;

@Component
public class AdminKafkaGateway implements KafkaGateway {

    private final StreamcoreProperties properties;
    private final StreamcoreMetrics metrics;

    public AdminKafkaGateway(StreamcoreProperties properties, StreamcoreMetrics metrics) {
        this.metrics = metrics;
        this.properties = properties;
    }

    @Override
    public KafkaSession open(ClusterConnection connection) {
        return new TimedKafkaSession(TimedKafkaSession.timed(metrics, StreamcoreMetrics.Operation.OPEN,
                () -> new AdminKafkaSession(connection, properties)), metrics);
    }
}
