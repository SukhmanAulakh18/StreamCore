package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** All SQL is parameterised and every query is scoped by workspace. */
@Repository
public class ClusterRepository {

    private static final RowMapper<Cluster> MAPPER = (rs, i) -> new Cluster(
            rs.getObject("id", UUID.class),
            rs.getString("name"),
            rs.getString("bootstrap_servers"),
            rs.getString("security_protocol"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            rs.getObject("updated_at", OffsetDateTime.class).toInstant());

    private static final String COLUMNS = "id, name, bootstrap_servers, security_protocol, created_at, updated_at";

    private final JdbcClient jdbc;

    public ClusterRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean workspaceExists(String workspaceId) {
        return jdbc.sql("select count(*) from workspaces where id = :id")
                .param("id", workspaceId).query(Long.class).single() > 0;
    }

    public Cluster insert(String workspaceId, Cluster c) {
        return jdbc.sql("""
                insert into clusters (id, workspace_id, name, bootstrap_servers, security_protocol, created_at, updated_at)
                values (:id, :ws, :name, :bootstrap, :protocol, :createdAt, :updatedAt)
                returning ${COLUMNS}
                """.replace("${COLUMNS}", COLUMNS))
                .param("id", c.id())
                .param("ws", workspaceId)
                .param("name", c.name())
                .param("bootstrap", c.bootstrapServers())
                .param("protocol", c.securityProtocol())
                .param("createdAt", Timestamp.from(c.createdAt()))
                .param("updatedAt", Timestamp.from(c.updatedAt()))
                .query(MAPPER).single();
    }

    public Optional<Cluster> find(String workspaceId, UUID id) {
        return jdbc.sql("select " + COLUMNS + " from clusters where workspace_id = :ws and id = :id")
                .param("ws", workspaceId).param("id", id).query(MAPPER).optional();
    }

    /** Newest first; {@code after} is the keyset of the last row of the previous page. */
    public List<Cluster> page(String workspaceId, Instant afterCreatedAt, UUID afterId, int limit) {
        if (afterCreatedAt == null) {
            return jdbc.sql("select " + COLUMNS + " from clusters where workspace_id = :ws"
                            + " order by created_at desc, id desc limit :limit")
                    .param("ws", workspaceId).param("limit", limit).query(MAPPER).list();
        }
        return jdbc.sql("select " + COLUMNS + " from clusters where workspace_id = :ws"
                        + " and (created_at, id) < (cast(:ts as timestamptz), cast(:afterId as uuid))"
                        + " order by created_at desc, id desc limit :limit")
                .param("ws", workspaceId)
                .param("ts", Timestamp.from(afterCreatedAt))
                .param("afterId", afterId)
                .param("limit", limit)
                .query(MAPPER).list();
    }

    public Optional<Cluster> update(String workspaceId, UUID id, String name, String bootstrapServers, Instant now) {
        return jdbc.sql("update clusters set name = coalesce(:name, name),"
                        + " bootstrap_servers = coalesce(:bootstrap, bootstrap_servers), updated_at = :now"
                        + " where workspace_id = :ws and id = :id returning " + COLUMNS)
                .param("name", name)
                .param("bootstrap", bootstrapServers)
                .param("now", Timestamp.from(now))
                .param("ws", workspaceId)
                .param("id", id)
                .query(MAPPER).optional();
    }

    public boolean delete(String workspaceId, UUID id) {
        return jdbc.sql("delete from clusters where workspace_id = :ws and id = :id")
                .param("ws", workspaceId).param("id", id).update() > 0;
    }
}
