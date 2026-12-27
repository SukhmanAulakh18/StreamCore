package io.github.sukhmanaulakh18.streamcore.lab;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;

/** Leftovers of a crashed run are found by name and age, and only the old ones are removed. */
class LabCleanupTest {

    private static UUID idCreatedAgo(Duration ago) {
        long ms = System.currentTimeMillis() - ago.toMillis();
        return new UUID((ms << 16) | 0x7000L | 0x123L, 0x8000000000000001L);
    }

    @Test
    void removesOnlyLeftoversOlderThanTheGivenAge() throws Exception {
        Target t = LabInfra.targetWithoutToxiproxy();
        UUID old = idCreatedAgo(Duration.ofHours(3));
        UUID fresh = RunIds.newRunId();
        try (Admin admin = Admin.create(KafkaOps.clientProperties(t));
                Connection c = DriverManager.getConnection(t.jdbcUrl(), t.jdbcUser(), t.jdbcPassword())) {
            for (UUID id : List.of(old, fresh)) {
                admin.createTopics(List.of(new NewTopic(RunIds.ordersTopic(id), Optional.of(1), Optional.empty()),
                        new NewTopic(RunIds.dlqTopic(id), Optional.of(1), Optional.empty()))).all()
                        .get(30, TimeUnit.SECONDS);
                c.createStatement().execute("create table " + RunIds.effectsTable(id) + " (id int)");
            }

            LabCleanup.Result dry = LabCleanup.cleanup(t, Duration.ofHours(1), true, null);
            assertThat(dry.topics()).containsExactlyInAnyOrder(RunIds.ordersTopic(old), RunIds.dlqTopic(old));
            assertThat(topics(admin)).contains(RunIds.ordersTopic(old));

            LabCleanup.Result res = LabCleanup.cleanup(t, Duration.ofHours(1), false, null);
            assertThat(res.failures()).isEmpty();
            assertThat(res.tables()).containsExactly(RunIds.effectsTable(old));
            assertThat(res.skipped()).contains(RunIds.ordersTopic(fresh), RunIds.effectsTable(fresh));
            assertThat(topics(admin)).doesNotContain(RunIds.ordersTopic(old), RunIds.dlqTopic(old))
                    .contains(RunIds.ordersTopic(fresh), RunIds.dlqTopic(fresh));
            assertThat(tableExists(c, RunIds.effectsTable(old))).isFalse();
            assertThat(tableExists(c, RunIds.effectsTable(fresh))).isTrue();

            // age zero removes everything the lab made
            LabCleanup.cleanup(t, Duration.ZERO, false, null);
            assertThat(topics(admin)).noneMatch(n -> n.startsWith("lab-"));
            assertThat(tableExists(c, RunIds.effectsTable(fresh))).isFalse();
        }
    }

    @Test
    void cleaningOneRunLeavesEveryOtherRunsResourcesAlone() throws Exception {
        Target t = LabInfra.target();
        ToxiproxyClient toxi = new ToxiproxyClient(t.toxiproxy().apiUrl());
        UUID interrupted = idCreatedAgo(Duration.ofHours(3));
        UUID other = idCreatedAgo(Duration.ofHours(4)); // older, so only its id can protect it
        try (Admin admin = Admin.create(KafkaOps.clientProperties(t));
                Connection c = DriverManager.getConnection(t.jdbcUrl(), t.jdbcUser(), t.jdbcPassword())) {
            int port = 8700;
            for (UUID id : List.of(interrupted, other)) {
                admin.createTopics(List.of(new NewTopic(RunIds.ordersTopic(id), Optional.of(1), Optional.empty()),
                        new NewTopic(RunIds.dlqTopic(id), Optional.of(1), Optional.empty()))).all()
                        .get(30, TimeUnit.SECONDS);
                c.createStatement().execute("create table " + RunIds.effectsTable(id) + " (id int)");
                toxi.createProxy(RunIds.proxyName(id), "0.0.0.0:" + port++, "localhost:1");
            }
            try {
                LabCleanup.Result res = LabCleanup.cleanupRun(t, interrupted, null);

                assertThat(res.failures()).isEmpty();
                assertThat(res.topics()).containsExactlyInAnyOrder(RunIds.ordersTopic(interrupted),
                        RunIds.dlqTopic(interrupted));
                assertThat(res.tables()).containsExactly(RunIds.effectsTable(interrupted));
                assertThat(res.proxies()).containsExactly(RunIds.proxyName(interrupted));
                assertThat(topics(admin)).contains(RunIds.ordersTopic(other), RunIds.dlqTopic(other))
                        .doesNotContain(RunIds.ordersTopic(interrupted), RunIds.dlqTopic(interrupted));
                assertThat(tableExists(c, RunIds.effectsTable(other))).isTrue();
                assertThat(toxi.proxyNames()).contains(RunIds.proxyName(other))
                        .doesNotContain(RunIds.proxyName(interrupted));
            } finally {
                LabCleanup.cleanup(t, Duration.ZERO, false, null);
            }
        }
    }

    @Test
    void cliRunExitCodesAndReportFile() throws Exception {
        Target t = LabInfra.targetWithoutToxiproxy();
        java.nio.file.Path report = java.nio.file.Files.createTempFile("lab-report", ".json");
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.PrintStream ps = new java.io.PrintStream(out, true, java.nio.charset.StandardCharsets.UTF_8);
        String[] base = {"run", "duplicate", "--bootstrap", t.bootstrapServers(), "--jdbc-url", t.jdbcUrl(),
                "--jdbc-user", t.jdbcUser(), "--jdbc-password-env", "LAB_PW", "--out", report.toString()};
        java.util.Map<String, String> env = java.util.Map.of("LAB_PW", t.jdbcPassword());

        assertThat(io.github.sukhmanaulakh18.streamcore.lab.cli.LabCli.execute(base, env, ps, ps)).isZero();
        String summary = out.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(summary).contains("Result: PASSED").contains("PASS  no_duplicates").doesNotContain(t.jdbcPassword());
        var json = tools.jackson.databind.json.JsonMapper.builder().build()
                .readTree(java.nio.file.Files.readString(report));
        assertThat(json.get("cleanup").asString()).isEqualTo("done");

        String[] bugged = java.util.Arrays.copyOf(base, base.length + 2);
        bugged[base.length] = "--bug";
        bugged[base.length + 1] = "not_idempotent";
        assertThat(io.github.sukhmanaulakh18.streamcore.lab.cli.LabCli.execute(bugged, env, ps, ps)).isEqualTo(1);
        assertThat(out.toString(java.nio.charset.StandardCharsets.UTF_8)).contains("FAIL  no_duplicates");
    }

    private static java.util.Set<String> topics(Admin admin) throws Exception {
        return admin.listTopics().names().get(30, TimeUnit.SECONDS);
    }

    private static boolean tableExists(Connection c, String name) throws Exception {
        try (ResultSet rs = c.createStatement()
                .executeQuery("select count(*) from information_schema.tables where table_name = '" + name + "'")) {
            rs.next();
            return rs.getInt(1) == 1;
        }
    }
}
