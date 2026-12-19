package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import org.springframework.stereotype.Component;

@Component
public class AdminKafkaGateway implements KafkaGateway {

    private final StreamcoreProperties properties;

    public AdminKafkaGateway(StreamcoreProperties properties) {
        this.properties = properties;
    }

    @Override
    public KafkaSession open(String bootstrapServers) {
        return new AdminKafkaSession(bootstrapServers, properties);
    }
}
