package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.TopicSummary;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/** Topic settings (the DLQ mark) and the DLQ list (ADR-0019). Kafka itself is never changed. */
@Service
public class TopicSettingsService {

    private final SessionRunner runner;
    private final ClusterService clusters;
    private final TopicSettingsRepository repository;
    private final WorkspaceTx tx;
    private final AuditLog audit;

    public TopicSettingsService(SessionRunner runner, ClusterService clusters, TopicSettingsRepository repository,
            WorkspaceTx tx, AuditLog audit) {
        this.runner = runner;
        this.clusters = clusters;
        this.repository = repository;
        this.tx = tx;
        this.audit = audit;
    }

    /** {@code body} must be exactly {@code {"dlq": true|false|null}}. Returns the stored value. */
    public Boolean put(UUID ws, String clusterId, String topic, JsonNode body) {
        UUID cluster = clusters.get(ws, clusterId).id();
        if (body == null || !body.isObject() || !body.has("dlq") || body.size() != 1) {
            throw ApiException.validation("dlq", "The body must be an object with exactly the field dlq.");
        }
        JsonNode value = body.get("dlq");
        if (!value.isNull() && !value.isBoolean()) {
            throw ApiException.validation("dlq", "Must be true, false or null.");
        }
        Boolean dlq = value.isNull() ? null : value.asBoolean();
        if (!TopicService.TOPIC_NAME.matcher(topic).matches()) {
            throw ApiException.notFound("Topic");
        }
        runner.run(ws, clusterId, session -> {
            if (session.describeTopics(List.of(topic)).isEmpty()) {
                throw ApiException.notFound("Topic");
            }
            return null;
        });
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        tx.inWorkspace(ws, () -> {
            Boolean before = repository.mark(ws, cluster, topic);
            if (dlq == null) {
                repository.clear(ws, cluster, topic);
            } else {
                repository.put(ws, cluster, topic, dlq, now);
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("cluster", cluster.toString());
            details.put("topic", topic);
            details.put("from", before);
            details.put("to", dlq);
            audit.append(ws, "topic.settings_changed", cluster + "/" + topic, details);
        });
        return dlq;
    }

    /** Topics that are DLQs by marking or by name convention, sorted by name. Internal topics are left out. */
    public List<TopicSummary> dlqs(UUID ws, String clusterId) {
        UUID cluster = clusters.get(ws, clusterId).id();
        Map<String, Boolean> marks = tx.inWorkspace(ws, () -> repository.marks(ws, cluster));
        return runner.run(ws, clusterId, session -> {
            List<String> names = session.listTopicNames().stream()
                    .filter(n -> !n.startsWith("__"))
                    .filter(n -> !"no".equals(DlqRules.status(n, marks.get(n))))
                    .toList();
            return session.describeTopics(names).stream().map(t -> summary(t, marks)).toList();
        });
    }

    static TopicSummary summary(TopicMetadata t, Map<String, Boolean> marks) {
        return new TopicSummary(t.name(), t.partitions().size(), t.replicationFactor(), t.internal(), t.messageCount(),
                DlqRules.status(t.name(), marks.get(t.name())));
    }
}
