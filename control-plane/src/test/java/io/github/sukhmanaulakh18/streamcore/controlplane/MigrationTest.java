package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;

/** V1 (Phase 3, text workspace ids) to the latest schema keeps existing clusters in their workspaces. */
class MigrationTest extends IntegrationTestBase {

    @Test
    void phase3DatabaseUpgradesAndKeepsTheClusterInWorkspaceLocal() throws Exception {
        String db = "migtest_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "streamcore", "bootstrap");
                Statement st = admin.createStatement()) {
            st.execute("create database " + db + " owner streamcore_owner");
        }
        String url = POSTGRES.getJdbcUrl().replace("/streamcore", "/" + db);
        Map<String, String> placeholders = Map.of("appRole", "streamcore_app");

        Flyway.configure().dataSource(url, "streamcore_owner", OWNER_PASSWORD).placeholders(placeholders)
                .target(MigrationVersion.fromVersion("1")).load().migrate();
        try (Connection c = DriverManager.getConnection(url, "streamcore_owner", OWNER_PASSWORD);
                Statement st = c.createStatement()) {
            st.execute("insert into workspaces (id, name) values ('team-a', 'Team A')");
            st.execute("insert into clusters (id, workspace_id, name, bootstrap_servers, security_protocol, created_at, updated_at)"
                    + " values ('11111111-1111-4111-8111-111111111111', 'local', 'old', 'kafka:9092', 'PLAINTEXT', now(), now()),"
                    + " ('22222222-2222-4222-8222-222222222222', 'team-a', 'other', 'kafka:9092', 'PLAINTEXT', now(), now())");
        }

        var result = Flyway.configure().dataSource(url, "streamcore_owner", OWNER_PASSWORD).placeholders(placeholders)
                .load().migrate();
        assertThat(result.success).isTrue();

        try (Connection c = DriverManager.getConnection(url, "streamcore_owner", OWNER_PASSWORD);
                Statement st = c.createStatement()) {
            st.execute("select set_config('streamcore.workspace_id', (select id::text from workspaces where slug = 'local'), false)");
            try (ResultSet rs = st.executeQuery("select w.slug, c.name from clusters c join workspaces w on w.id = c.workspace_id"
                    + " order by w.slug")) {
                // team-a's cluster is hidden by row-level security here; only local's is visible
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("local");
                assertThat(rs.getString(2)).isEqualTo("old");
                assertThat(rs.next()).isFalse();
            }
            st.execute("select set_config('streamcore.workspace_id', (select id::text from workspaces where slug = 'team-a'), false)");
            try (ResultSet rs = st.executeQuery("select w.slug from clusters c join workspaces w on w.id = c.workspace_id")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("team-a");
            }
            try (ResultSet rs = st.executeQuery("select data_type from information_schema.columns where table_name = 'workspaces'"
                    + " and column_name = 'id'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("uuid");
            }
            try (ResultSet rs = st.executeQuery("select count(*) from workspaces where slug = 'local'")) {
                rs.next();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
        }
        // the runtime role got its grants from the placeholder
        try (Connection c = DriverManager.getConnection(url, "streamcore_app", APP_PASSWORD);
                Statement st = c.createStatement(); ResultSet rs = st.executeQuery("select count(*) from users")) {
            assertThat(rs.next()).isTrue();
        }
    }
}
