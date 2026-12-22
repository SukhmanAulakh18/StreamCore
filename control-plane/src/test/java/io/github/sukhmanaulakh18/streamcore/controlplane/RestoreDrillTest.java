package io.github.sukhmanaulakh18.streamcore.controlplane;

import static io.github.sukhmanaulakh18.streamcore.controlplane.ProductionContainers.post;
import static io.github.sukhmanaulakh18.streamcore.controlplane.ProductionContainers.registration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCipher;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCryptoException;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.Keyring;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.KeyringKeyWrapper;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.Container;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The restore drill of ADR-0024: data created through the application is dumped with {@code pg_dump -Fc} and restored
 * into an empty database on a second server. The migrations must validate, every table must have the same number of
 * rows, the audit chains must verify with the application's verifier, and the stored cluster credential must decrypt
 * with the same keyring and not with another one.
 */
class RestoreDrillTest {

    private static final String SECRET = "drill-broker-password";
    private static final Pattern ID = Pattern.compile("\"id\":\"([0-9a-f-]{36})\"");

    @TempDir
    Path dir;

    private static Connection superuser(PostgreSQLContainer db) throws SQLException {
        return DriverManager.getConnection(db.getJdbcUrl(), "streamcore", "bootstrap");
    }

    private static Map<String, Long> rowCounts(PostgreSQLContainer db) throws SQLException {
        Map<String, Long> counts = new LinkedHashMap<>();
        try (Connection c = superuser(db); Statement st = c.createStatement(); Statement count = c.createStatement();
                ResultSet tables = st.executeQuery("select format('%I.%I', table_schema, table_name)"
                        + " from information_schema.tables where table_type = 'BASE TABLE'"
                        + " and table_schema not in ('pg_catalog', 'information_schema') order by 1")) {
            while (tables.next()) {
                try (ResultSet n = count.executeQuery("select count(*) from " + tables.getString(1))) {
                    n.next();
                    counts.put(tables.getString(1), n.getLong(1));
                }
            }
        }
        return counts;
    }

    private static void exec(PostgreSQLContainer db, String... command) throws Exception {
        Container.ExecResult result = db.execInContainer(command);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    }

    @Test
    void aDumpRestoredIntoAnEmptyDatabaseIsCompleteVerifiableAndNeedsItsKeyring() throws Exception {
        Path dump = dir.resolve("streamcore.dump");
        UUID workspace;
        UUID cluster;
        Map<String, Long> expected;
        try (PostgreSQLContainer source = ProductionContainers.postgres()) {
            source.start();
            try (ConfigurableApplicationContext app = ProductionContainers.start(source)) {
                HttpResponse<String> registered =
                        post(app, "/api/v1/auth/register", registration("drill@example.test"), Map.of());
                assertThat(registered.statusCode()).as(registered.body()).isEqualTo(201);
                Map<String, String> session = new LinkedHashMap<>();
                StringBuilder cookies = new StringBuilder();
                for (String c : registered.headers().allValues("set-cookie")) {
                    String pair = c.substring(0, c.indexOf(';'));
                    cookies.append(cookies.isEmpty() ? "" : "; ").append(pair);
                    if (pair.startsWith("XSRF-TOKEN=")) {
                        session.put("X-XSRF-TOKEN", pair.substring("XSRF-TOKEN=".length()));
                    }
                }
                session.put("Cookie", cookies.toString());
                HttpResponse<String> created = post(app, "/api/v1/workspaces/local/clusters",
                        "{\"name\":\"drill\",\"bootstrapServers\":\"localhost:9092\",\"securityProtocol\":\"SASL_PLAINTEXT\","
                                + "\"credentials\":{\"sasl\":{\"mechanism\":\"PLAIN\",\"username\":\"u\",\"password\":\""
                                + SECRET + "\"}}}", session);
                assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
                Matcher id = ID.matcher(created.body());
                assertThat(id.find()).isTrue();
                cluster = UUID.fromString(id.group(1));
                post(app, "/api/v1/auth/login",
                        "{\"email\":\"drill@example.test\",\"password\":\"wrong-password-000\"}", Map.of());
            }
            try (Connection c = superuser(source); Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("select id from workspaces where slug = 'local'")) {
                rs.next();
                workspace = rs.getObject(1, UUID.class);
            }
            expected = rowCounts(source);
            exec(source, "pg_dump", "-Fc", "-U", "streamcore", "-d", "streamcore", "-f", "/tmp/streamcore.dump");
            source.copyFileFromContainer("/tmp/streamcore.dump", dump.toString());
        }
        assertThat(expected.get("public.audit_events")).isGreaterThanOrEqualTo(3L);
        assertThat(expected.get("public.clusters")).isEqualTo(1L);
        // The dump holds ciphertext only.
        assertThat(java.nio.file.Files.readString(dump, StandardCharsets.ISO_8859_1)).doesNotContain(SECRET);

        try (PostgreSQLContainer target = ProductionContainers.postgres()) {
            target.start(); // roles only: an empty database, as on a new host
            assertThat(rowCounts(target)).isEmpty();
            target.copyFileToContainer(org.testcontainers.utility.MountableFile.forHostPath(dump, 0644), "/tmp/in.dump");
            exec(target, "pg_restore", "-U", "streamcore", "-d", "streamcore", "--exit-on-error", "--single-transaction",
                    "/tmp/in.dump");

            Flyway.configure()
                    .dataSource(target.getJdbcUrl(), "streamcore_owner", ProductionContainers.OWNER_PASSWORD)
                    .placeholders(Map.of("appRole", "streamcore_app")).load().validate();
            assertThat(rowCounts(target)).isEqualTo(expected);

            try (ConfigurableApplicationContext app = ProductionContainers.start(target)) {
                TransactionTemplate tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
                WorkspaceTx workspaceTx = app.getBean(WorkspaceTx.class);
                AuditLog audit = app.getBean(AuditLog.class);
                for (UUID chain : new UUID[] {workspace, null}) {
                    AuditLog.Verification result = tx.execute(status -> audit.verify(chain));
                    assertThat(result.ok()).isTrue();
                    assertThat(result.checked()).isPositive();
                }
                byte[] envelope = workspaceTx.inWorkspace(workspace,
                        () -> app.getBean(ClusterRepository.class).envelopes(workspace)).get(0).ciphertext();
                assertThat(new String(app.getBean(CredentialCipher.class).decrypt(workspace, cluster, envelope),
                        StandardCharsets.UTF_8)).contains(SECRET);

                // The same key id with other key bytes cannot read it: a backup without its keyring is unreadable.
                String otherKey = "prod-1:ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=";
                CredentialCipher other = new CredentialCipher(new KeyringKeyWrapper(Keyring.parse(otherKey)));
                assertThatThrownBy(() -> other.decrypt(workspace, cluster, envelope))
                        .isInstanceOf(CredentialCryptoException.class);
            }
            // With a keyring that lacks the key id, the application refuses to start on the restored database.
            assertThatThrownBy(() -> ProductionContainers.start(target,
                    "streamcore.keyring=new-1:ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=").close())
                    .hasStackTraceContaining("which is not in the keyring");

            // The procedure of docs/runbooks/keyring-lost-or-compromised.md: with the old key gone for good, the
            // unreadable records are cleared and the application starts with a new keyring.
            try (Connection c = superuser(target); Statement st = c.createStatement()) {
                assertThat(st.executeUpdate("update clusters set credentials_ciphertext = null, credentials_key_id = null,"
                        + " credential_summary = null where credentials_key_id = 'prod-1'")).isEqualTo(1);
            }
            ProductionContainers.start(target,
                    "streamcore.keyring=new-1:ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=").close();
        }
    }
}
