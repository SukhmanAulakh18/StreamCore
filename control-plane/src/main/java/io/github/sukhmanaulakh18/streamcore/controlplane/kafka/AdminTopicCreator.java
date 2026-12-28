package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.stereotype.Component;

@Component
class AdminTopicCreator implements TopicCreator {

    private final StreamcoreProperties properties;

    AdminTopicCreator(StreamcoreProperties properties) {
        this.properties = properties;
    }

    @Override
    public void create(ClusterConnection connection, String name, int partitions, short replicationFactor,
            Map<String, String> configs) {
        Admin admin = Admin.create(AdminKafkaSession.config(connection, properties));
        try {
            NewTopic topic = new NewTopic(name, partitions, replicationFactor).configs(configs);
            AdminKafkaSession.await(admin.createTopics(List.of(topic)).all());
        } finally {
            admin.close(Duration.ofSeconds(2));
        }
    }
}
