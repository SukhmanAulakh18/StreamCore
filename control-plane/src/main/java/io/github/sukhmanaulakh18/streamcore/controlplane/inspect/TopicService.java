package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import java.util.UUID;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.PartitionInfo;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.TopicDetail;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.TopicSummary;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Cursors;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Paging;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public class TopicService {

    public static final Pattern TOPIC_NAME = Pattern.compile("^[A-Za-z0-9._-]{1,249}$");

    private final SessionRunner runner;
    private final TopicSettingsRepository settings;
    private final WorkspaceTx tx;

    public TopicService(SessionRunner runner, TopicSettingsRepository settings, WorkspaceTx tx) {
        this.runner = runner;
        this.settings = settings;
        this.tx = tx;
    }

    public Paging.Page<TopicSummary> list(
            UUID ws, String clusterId, Integer limitParam, String cursor, Boolean includeInternal, String q) {
        int limit = Paging.limit(limitParam);
        if (q != null && q.length() > 249) {
            throw ApiException.validation("q", "Must be at most 249 characters.");
        }
        String after = cursor == null ? null : Cursors.decodeText(cursor);
        String needle = q == null || q.isEmpty() ? null : q.toLowerCase(Locale.ROOT);
        boolean internal = Boolean.TRUE.equals(includeInternal);
        return runner.run(ws, clusterId, session -> {
            List<String> names = session.listTopicNames().stream()
                    .filter(n -> internal || !n.startsWith("__"))
                    .filter(n -> needle == null || n.toLowerCase(Locale.ROOT).contains(needle))
                    .filter(n -> after == null || n.compareTo(after) > 0)
                    .limit(limit + 1L)
                    .toList();
            boolean more = names.size() > limit;
            List<String> pageNames = more ? names.subList(0, limit) : names;
            UUID cluster = UUID.fromString(clusterId);
            Map<String, Boolean> marks = tx.inWorkspace(ws, () -> settings.marks(ws, cluster));
            List<TopicSummary> items = session.describeTopics(pageNames).stream()
                    .map(t -> TopicSettingsService.summary(t, marks))
                    .toList();
            return new Paging.Page<>(items, more ? Cursors.encodeText(pageNames.get(limit - 1)) : null);
        });
    }

    public TopicDetail get(UUID ws, String clusterId, String topic) {
        if (!TOPIC_NAME.matcher(topic).matches()) {
            // Validate the cluster first so an unknown workspace/cluster is reported as such.
            runner.run(ws, clusterId, s -> null);
            throw ApiException.notFound("Topic");
        }
        return runner.run(ws, clusterId, session -> {
            List<TopicMetadata> found = session.describeTopics(List.of(topic));
            if (found.isEmpty()) {
                throw ApiException.notFound("Topic");
            }
            TopicMetadata t = found.get(0);
            List<PartitionInfo> partitions = t.partitions().stream()
                    .map(p -> new PartitionInfo(
                            p.partition(), p.leader(), p.replicas(), p.inSyncReplicas(), p.startOffset(), p.endOffset()))
                    .toList();
            Map<String, Boolean> marks = tx.inWorkspace(ws, () -> settings.marks(ws, UUID.fromString(clusterId)));
            return new TopicDetail(t.name(), t.internal(), DlqRules.status(t.name(), marks.get(t.name())), partitions,
                    session.topicConfigs(topic));
        });
    }
}
