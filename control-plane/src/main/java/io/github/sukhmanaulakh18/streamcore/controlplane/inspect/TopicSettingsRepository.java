package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** StreamCore's own per-topic settings. Call only inside {@code WorkspaceTx.inWorkspace}: the table is under RLS. */
@Repository
public class TopicSettingsRepository {

    private final JdbcClient jdbc;

    public TopicSettingsRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Explicit DLQ markings of a cluster: topic to true or false. Topics without a row follow the convention. */
    public Map<String, Boolean> marks(UUID workspaceId, UUID clusterId) {
        Map<String, Boolean> out = new HashMap<>();
        jdbc.sql("select topic, dlq from topic_settings where workspace_id = :ws and cluster_id = :cluster and dlq is not null")
                .param("ws", workspaceId).param("cluster", clusterId)
                .query((rs, i) -> out.put(rs.getString(1), rs.getBoolean(2))).list();
        return out;
    }

    public Boolean mark(UUID workspaceId, UUID clusterId, String topic) {
        return jdbc.sql("select dlq from topic_settings where workspace_id = :ws and cluster_id = :cluster and topic = :topic")
                .param("ws", workspaceId).param("cluster", clusterId).param("topic", topic)
                .query((rs, i) -> rs.getObject(1, Boolean.class)).optional().orElse(null);
    }

    public void put(UUID workspaceId, UUID clusterId, String topic, boolean dlq, Instant now) {
        jdbc.sql("insert into topic_settings (cluster_id, workspace_id, topic, dlq, updated_at)"
                        + " values (:cluster, :ws, :topic, :dlq, :now)"
                        + " on conflict (cluster_id, topic) do update set dlq = excluded.dlq, updated_at = excluded.updated_at")
                .param("cluster", clusterId).param("ws", workspaceId).param("topic", topic).param("dlq", dlq)
                .param("now", Timestamp.from(now)).update();
    }

    /** Back to the name convention. */
    public void clear(UUID workspaceId, UUID clusterId, String topic) {
        jdbc.sql("delete from topic_settings where workspace_id = :ws and cluster_id = :cluster and topic = :topic")
                .param("ws", workspaceId).param("cluster", clusterId).param("topic", topic).update();
    }
}
