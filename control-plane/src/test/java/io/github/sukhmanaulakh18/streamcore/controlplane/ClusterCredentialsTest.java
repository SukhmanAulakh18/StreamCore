package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/** ADR-0017, threats T-2 and T-3: credentials are write-only, encrypted at rest, validated, and never logged. */
class ClusterCredentialsTest extends IntegrationTestBase {

    /** A distinctive fragment of {@link SaslKafka#PASSWORD} that survives both JSON and JAAS escaping. */
    private static final String PASSWORD_FRAGMENT = "ss'w;ord";

    private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final List<String> bodies = new ArrayList<>();

    @BeforeEach
    void capture() {
        cleanClusters();
        // The first account ever registered becomes owner of every workspace; make sure that is not a test's own user.
        if (OWNER.sql("select count(*) from users").query(Long.class).single() == 0) {
            signedUp(uniqueEmail());
        }
        logs.start();
        root.addAppender(logs);
    }

    @AfterEach
    void release() {
        root.detachAppender(logs);
    }

    private Response record(Response r) {
        bodies.add(r.status() + " " + r.body());
        return r;
    }

    private static Map<String, Object> sasl(String mechanism, String user, String password) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("mechanism", mechanism);
        s.put("username", user);
        s.put("password", password);
        return Map.of("sasl", s);
    }

    private String create(String name, String bootstrap, String protocol, Map<String, Object> credentials) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("bootstrapServers", bootstrap);
        body.put("securityProtocol", protocol);
        if (credentials != null) {
            body.put("credentials", credentials);
        }
        Response r = record(post(CLUSTERS, JSON.writeValueAsString(body)));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asString();
    }

    private Response createRaw(Map<String, Object> body) {
        return record(post(CLUSTERS, JSON.writeValueAsString(body)));
    }

    private Response patchRaw(String id, Map<String, Object> body) {
        return record(patch(clusterPath(id), JSON.writeValueAsString(body)));
    }

    private static List<String> fields(Response r) {
        List<String> out = new ArrayList<>();
        r.json().get("errors").forEach(e -> out.add(e.get("field").asString()));
        return out;
    }

    // ---- a real SASL/SCRAM-SHA-512 broker --------------------------------------------------------------------

    @Test
    void saslScramClusterWorksEndToEndAndNeverLeaksTheSecret() {
        SaslKafka kafka = SaslKafka.get();
        String topic = "sasl-topic-" + UUID.randomUUID();
        kafka.createTopicWithRecord(topic, "k1", "hello-sasl");

        String id = create("sasl-" + UUID.randomUUID(), kafka.saslBootstrap(), "SASL_PLAINTEXT",
                sasl("SCRAM-SHA-512", SaslKafka.USER, SaslKafka.PASSWORD));

        JsonNode summary = record(get(clusterPath(id))).json().get("credentialSummary");
        assertThat(summary.get("saslMechanism").asString()).isEqualTo("SCRAM-SHA-512");
        assertThat(summary.get("saslUsername").asString()).isEqualTo(SaslKafka.USER);
        assertThat(summary.get("tlsCa").asBoolean()).isFalse();
        assertThat(summary.get("tlsClientCert").asBoolean()).isFalse();
        assertThat(record(get(CLUSTERS + "?limit=50")).body()).contains("credentialSummary").doesNotContain("credentials\"");

        Response test = record(post(clusterPath(id) + "/test-connection", ""));
        assertThat(test.json().get("ok").asBoolean()).as(test.body()).isTrue();
        assertThat(test.json().get("brokerCount").asInt()).isEqualTo(1);

        Response topics = record(get(clusterPath(id) + "/topics"));
        assertThat(topics.status()).isEqualTo(200);
        assertThat(topics.body()).contains(topic);
        assertThat(record(get(clusterPath(id) + "/topics/" + topic)).status()).isEqualTo(200);
        Response events = record(get(clusterPath(id) + "/topics/" + topic + "/events?partition=0"));
        assertThat(events.status()).as(events.body()).isEqualTo(200);
        assertThat(events.json().get("items")).hasSize(1);
        assertThat(events.body()).contains("hello-sasl");
        assertThat(record(get(clusterPath(id) + "/consumer-groups")).status()).isEqualTo(200);

        // a wrong password is a normal 200 with ok=false and a short error
        String wrong = create("sasl-wrong-" + UUID.randomUUID(), kafka.saslBootstrap(), "SASL_PLAINTEXT",
                sasl("SCRAM-SHA-512", SaslKafka.USER, "not-the-password"));
        Response bad = record(post(clusterPath(wrong) + "/test-connection", ""));
        assertThat(bad.status()).isEqualTo(200);
        assertThat(bad.json().get("ok").asBoolean()).isFalse();
        assertThat(bad.json().get("error").asString()).isNotBlank().hasSizeLessThanOrEqualTo(300)
                .doesNotContain("not-the-password");

        // the credentials change is audited with the summary only
        Response audit = record(get("/api/v1/workspaces/local/audit-events?limit=200&action=cluster.credentials_changed"));
        assertThat(audit.body()).contains("SCRAM-SHA-512").contains(SaslKafka.USER);

        // nothing returned by the API holds the secret
        for (String body : bodies) {
            assertThat(body).doesNotContain(PASSWORD_FRAGMENT).doesNotContain("not-the-password");
        }

        // the database holds an opaque envelope: no password, no user name in the ciphertext, no secret in the summary
        Map<String, Object> row = ownerTx(workspaceId("local"), j -> j.sql(
                "select credentials_ciphertext, credentials_key_id, credential_summary::text as summary"
                        + " from clusters where id = :id").param("id", UUID.fromString(id)).query().singleRow());
        byte[] ciphertext = (byte[]) row.get("credentials_ciphertext");
        String raw = new String(ciphertext, StandardCharsets.ISO_8859_1);
        assertThat(raw).doesNotContain(PASSWORD_FRAGMENT).doesNotContain(SaslKafka.USER).doesNotContain("SCRAM");
        assertThat(ciphertext[0]).isEqualTo((byte) 1);
        assertThat(row.get("credentials_key_id")).isEqualTo("test-1");
        assertThat((String) row.get("summary")).doesNotContain(PASSWORD_FRAGMENT).doesNotContain("password");
        // every other column too
        String everything = ownerTx(workspaceId("local"), j -> j.sql("select string_agg(c::text, '|') from clusters c")
                .query(String.class).single());
        assertThat(everything).doesNotContain(PASSWORD_FRAGMENT);
        String auditRows = ownerTx(workspaceId("local"), j -> j.sql("select string_agg(a::text, '|') from audit_events a")
                .query(String.class).single());
        assertThat(auditRows).doesNotContain(PASSWORD_FRAGMENT);

        // and no log line, from the application or from the Kafka clients, has it
        assertThat(logs.list).isNotEmpty();
        for (ILoggingEvent e : new ArrayList<>(logs.list)) {
            String line = e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : e.getThrowableProxy().getMessage());
            assertThat(line).as(e.getLoggerName()).doesNotContain(PASSWORD_FRAGMENT).doesNotContain("not-the-password");
        }
    }

    // ---- validation and PATCH semantics ----------------------------------------------------------------------

    @Test
    void protocolAndCredentialRulesAre400WithFieldErrors() {
        Response r = createRaw(Map.of("name", "a", "bootstrapServers", "localhost:9092", "securityProtocol", "SASL_SSL"));
        assertThat(r.status()).isEqualTo(400);
        assertThat(fields(r)).containsExactly("credentials.sasl");

        assertThat(fields(createRaw(Map.of("name", "a", "bootstrapServers", "localhost:9092", "securityProtocol", "SSL",
                "credentials", sasl("PLAIN", "u", "p"))))).containsExactly("credentials.sasl");
        assertThat(fields(createRaw(Map.of("name", "a", "bootstrapServers", "localhost:9092",
                "credentials", sasl("PLAIN", "u", "p"))))).containsExactly("credentials.sasl");
        assertThat(fields(createRaw(Map.of("name", "a", "bootstrapServers", "localhost:9092",
                "credentials", Map.of("tls", Map.of("caPem", "x")))))).contains("credentials.tls");
        assertThat(createRaw(Map.of("name", "a", "bootstrapServers", "localhost:9092", "securityProtocol", "SASL_SSL",
                "credentials", Map.of("sasl", Map.of("mechanism", "PLAIN", "username", "u", "password", "p", "extra", 1))))
                .status()).isEqualTo(400);
        assertThat(clusterCount(null)).isZero();
    }

    @Test
    void badPemsAreRejectedWithoutEchoingThem() {
        String secret = "-----BEGIN PRIVATE KEY-----\nTOPSECRETKEYBYTES\n-----END PRIVATE KEY-----";
        Response r = createRaw(Map.of("name", "a", "bootstrapServers", "localhost:9092", "securityProtocol", "SSL",
                "credentials", Map.of("tls", Map.of("caPem", "not a cert", "clientCertPem", "also not",
                        "clientKeyPem", secret, "clientKeyPassword", "TOPSECRETPASSWORD"))));
        assertThat(r.status()).isEqualTo(400);
        assertThat(fields(r)).contains("credentials.tls.caPem", "credentials.tls.clientCertPem", "credentials.tls.clientKeyPem");
        assertThat(r.body()).doesNotContain("TOPSECRET").doesNotContain("not a cert");
        for (ILoggingEvent e : new ArrayList<>(logs.list)) {
            assertThat(e.getFormattedMessage()).doesNotContain("TOPSECRET");
        }
    }

    @Test
    void patchReplacesClearsAndChecksProtocolFit() {
        String id = create("patched-" + UUID.randomUUID(), "localhost:9092", "SASL_SSL", sasl("PLAIN", "alice", "pw-one"));
        String path = clusterPath(id);

        // credentials + clearCredentials together
        assertThat(patchRaw(id, Map.of("credentials", sasl("PLAIN", "bob", "pw"), "clearCredentials", true)).status())
                .isEqualTo(400);
        // protocol no longer fits the stored credentials
        Response mismatch = patchRaw(id, Map.of("securityProtocol", "PLAINTEXT"));
        assertThat(mismatch.status()).isEqualTo(400);
        assertThat(fields(mismatch)).containsExactly("securityProtocol");
        assertThat(get(path).json().get("securityProtocol").asString()).isEqualTo("SASL_SSL");
        // clearing while the protocol still needs SASL
        assertThat(patchRaw(id, Map.of("clearCredentials", true)).status()).isEqualTo(400);

        // replacing credentials replaces everything
        Response replaced = patchRaw(id, Map.of("credentials", sasl("SCRAM-SHA-256", "carol", "pw-two")));
        assertThat(replaced.status()).isEqualTo(200);
        assertThat(replaced.json().get("credentialSummary").get("saslUsername").asString()).isEqualTo("carol");
        assertThat(replaced.json().get("credentialSummary").get("saslMechanism").asString()).isEqualTo("SCRAM-SHA-256");

        // protocol and credentials change together: allowed
        Response both = patchRaw(id, Map.of("securityProtocol", "SSL", "clearCredentials", true));
        assertThat(both.status()).isEqualTo(200);
        assertThat(both.json().get("securityProtocol").asString()).isEqualTo("SSL");
        assertThat(both.json().get("credentialSummary").isNull()).isTrue();
        assertThat(clusterCount("credentials_ciphertext is not null or credentials_key_id is not null"
                + " or credential_summary is not null")).isZero();

        // the audit log has the changes, without secrets
        String audit = get("/api/v1/workspaces/local/audit-events?limit=200").body();
        assertThat(audit).contains("cluster.credentials_changed").contains("cluster.credentials_cleared")
                .doesNotContain("pw-one").doesNotContain("pw-two");

        // a cluster with no credentials can gain them
        String plain = register("plain-" + UUID.randomUUID(), "localhost:9092");
        assertThat(patchRaw(plain, Map.of("securityProtocol", "SASL_PLAINTEXT")).status()).isEqualTo(400);
        Response gained = patchRaw(plain, Map.of("securityProtocol", "SASL_PLAINTEXT",
                "credentials", sasl("PLAIN", "dave", "pw-three")));
        assertThat(gained.status()).isEqualTo(200);
        assertThat(gained.json().get("credentialSummary").get("saslUsername").asString()).isEqualTo("dave");
    }

    @Test
    void databaseRefusesHalfStoredCredentialsAndUnknownProtocols() {
        String id = register("db-" + UUID.randomUUID(), "localhost:9092");
        UUID ws = workspaceId("local");
        for (String sql : List.of(
                "update clusters set credentials_ciphertext = '\\x01'::bytea",
                "update clusters set credentials_key_id = 'k'",
                "update clusters set security_protocol = 'KERBEROS'")) {
            try {
                ownerTx(ws, j -> j.sql(sql + " where id = :id").param("id", UUID.fromString(id)).update());
                throw new AssertionError("accepted: " + sql);
            } catch (org.springframework.dao.DataIntegrityViolationException expected) {
                assertThat(expected.getMostSpecificCause()).isInstanceOf(SQLException.class);
            }
        }
    }
}
