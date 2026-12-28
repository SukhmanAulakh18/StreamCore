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
import tools.jackson.databind.json.JsonMapper;

/**
 * All SQL is parameterised and every query is scoped by workspace. Call only inside {@code WorkspaceTx.inWorkspace}:
 * the table is under row-level security (ADR-0018).
 */
@Repository
public class ClusterRepository {

    /** The encrypted record exactly as stored. */
    public record StoredCredentials(byte[] ciphertext, String keyId) {}

    private static final String COLUMNS =
            "id, name, bootstrap_servers, security_protocol, credential_summary::text as credential_summary, is_sandbox, created_at, updated_at";

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final RowMapper<Cluster> mapper = (rs, i) -> new Cluster(
            rs.getObject("id", UUID.class),
            rs.getString("name"),
            rs.getString("bootstrap_servers"),
            rs.getString("security_protocol"),
            summary(rs.getString("credential_summary")),
            rs.getBoolean("is_sandbox"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            rs.getObject("updated_at", OffsetDateTime.class).toInstant());

    public ClusterRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    private CredentialSummary summary(String text) {
        return text == null ? null : json.readValue(text, CredentialSummary.class);
    }

    /** Insert; credentials, when given, are already encrypted. */
    /** Locks the row until the transaction ends; false when there is no such cluster. */
    public boolean lock(UUID workspaceId, UUID id) {
        return jdbc.sql("select id from clusters where workspace_id = :ws and id = :id for update")
                .param("ws", workspaceId).param("id", id).query(UUID.class).optional().isPresent();
    }

    public Cluster insert(UUID workspaceId, Cluster c, StoredCredentials creds) {
        return jdbc.sql("insert into clusters (id, workspace_id, name, bootstrap_servers, security_protocol,"
                        + " credentials_ciphertext, credentials_key_id, credential_summary, is_sandbox, created_at, updated_at)"
                        + " values (:id, :ws, :name, :bootstrap, :protocol, :ct, :keyId, cast(:summary as jsonb),"
                        + " :sandbox, :createdAt, :updatedAt) returning " + COLUMNS)
                .param("id", c.id())
                .param("ws", workspaceId)
                .param("name", c.name())
                .param("bootstrap", c.bootstrapServers())
                .param("protocol", c.securityProtocol())
                .param("ct", creds == null ? null : creds.ciphertext(), java.sql.Types.BINARY)
                .param("keyId", creds == null ? null : creds.keyId(), java.sql.Types.VARCHAR)
                .param("summary", c.credentialSummary() == null ? null : json.writeValueAsString(c.credentialSummary()),
                        java.sql.Types.VARCHAR)
                .param("sandbox", c.isSandbox())
                .param("createdAt", Timestamp.from(c.createdAt()))
                .param("updatedAt", Timestamp.from(c.updatedAt()))
                .query(mapper).single();
    }

    public Optional<StoredCredentials> findCredentials(UUID workspaceId, UUID id) {
        return jdbc.sql("select credentials_ciphertext, credentials_key_id from clusters"
                        + " where workspace_id = :ws and id = :id and credentials_ciphertext is not null")
                .param("ws", workspaceId).param("id", id)
                .query((rs, i) -> new StoredCredentials(rs.getBytes(1), rs.getString(2))).optional();
    }

    public void setCredentials(UUID workspaceId, UUID id, StoredCredentials creds, CredentialSummary summary) {
        jdbc.sql("update clusters set credentials_ciphertext = :ct, credentials_key_id = :keyId,"
                        + " credential_summary = cast(:summary as jsonb) where workspace_id = :ws and id = :id")
                .param("ct", creds.ciphertext()).param("keyId", creds.keyId())
                .param("summary", json.writeValueAsString(summary))
                .param("ws", workspaceId).param("id", id).update();
    }

    public void clearCredentials(UUID workspaceId, UUID id) {
        jdbc.sql("update clusters set credentials_ciphertext = null, credentials_key_id = null, credential_summary = null"
                        + " where workspace_id = :ws and id = :id")
                .param("ws", workspaceId).param("id", id).update();
    }

    /** Compare-and-swap used by rewrap: succeeds only if the row still holds {@code oldCiphertext}. */
    public boolean replaceEnvelope(UUID workspaceId, UUID id, byte[] oldCiphertext, StoredCredentials replacement) {
        return jdbc.sql("update clusters set credentials_ciphertext = :new, credentials_key_id = :keyId"
                        + " where workspace_id = :ws and id = :id and credentials_ciphertext = :old")
                .param("new", replacement.ciphertext()).param("keyId", replacement.keyId())
                .param("old", oldCiphertext).param("ws", workspaceId).param("id", id).update() > 0;
    }

    /** Id, key id and ciphertext of every cluster in the workspace that has credentials. */
    public record EnvelopeRow(UUID id, byte[] ciphertext, String keyId) {}

    public List<EnvelopeRow> envelopes(UUID workspaceId) {
        return jdbc.sql("select id, credentials_ciphertext, credentials_key_id from clusters"
                        + " where workspace_id = :ws and credentials_ciphertext is not null order by id")
                .param("ws", workspaceId)
                .query((rs, i) -> new EnvelopeRow(rs.getObject(1, UUID.class), rs.getBytes(2), rs.getString(3))).list();
    }

    public Optional<Cluster> find(UUID workspaceId, UUID id) {
        return jdbc.sql("select " + COLUMNS + " from clusters where workspace_id = :ws and id = :id")
                .param("ws", workspaceId).param("id", id).query(mapper).optional();
    }

    /** Newest first; {@code after} is the keyset of the last row of the previous page. */
    public List<Cluster> page(UUID workspaceId, Instant afterCreatedAt, UUID afterId, int limit) {
        if (afterCreatedAt == null) {
            return jdbc.sql("select " + COLUMNS + " from clusters where workspace_id = :ws"
                            + " order by created_at desc, id desc limit :limit")
                    .param("ws", workspaceId).param("limit", limit).query(mapper).list();
        }
        return jdbc.sql("select " + COLUMNS + " from clusters where workspace_id = :ws"
                        + " and (created_at, id) < (cast(:ts as timestamptz), cast(:afterId as uuid))"
                        + " order by created_at desc, id desc limit :limit")
                .param("ws", workspaceId)
                .param("ts", Timestamp.from(afterCreatedAt))
                .param("afterId", afterId)
                .param("limit", limit)
                .query(mapper).list();
    }

    public Optional<Cluster> update(
            UUID workspaceId, UUID id, String name, String bootstrapServers, String securityProtocol, Boolean sandbox, Instant now) {
        return jdbc.sql("update clusters set name = coalesce(:name, name),"
                        + " bootstrap_servers = coalesce(:bootstrap, bootstrap_servers),"
                        + " security_protocol = coalesce(:protocol, security_protocol),"
                        + " is_sandbox = coalesce(:sandbox, is_sandbox), updated_at = :now"
                        + " where workspace_id = :ws and id = :id returning " + COLUMNS)
                .param("name", name)
                .param("bootstrap", bootstrapServers)
                .param("protocol", securityProtocol)
                .param("sandbox", sandbox, java.sql.Types.BOOLEAN)
                .param("now", Timestamp.from(now))
                .param("ws", workspaceId)
                .param("id", id)
                .query(mapper).optional();
    }

    public boolean delete(UUID workspaceId, UUID id) {
        return jdbc.sql("delete from clusters where workspace_id = :ws and id = :id")
                .param("ws", workspaceId).param("id", id).update() > 0;
    }
}
