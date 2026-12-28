package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class DiagnosticsApiTest extends IntegrationTestBase {

    private static final String VALUE = "DIAG-SECRET-VALUE-7f3a91";
    private static final String KEY = "DIAG-SECRET-KEY-7f3a91";
    private static final String TOPIC = "diag-orders-" + UUID.randomUUID().toString().substring(0, 8);
    private static final String GROUP = TOPIC + "-group";

    @BeforeAll
    static void lagBehindAStoppedGroup() {
        KafkaFixture.createTopic(TOPIC, 1);
        KafkaFixture.produce(TOPIC, List.of(KafkaFixture.Rec.of(KEY, VALUE)));
        try (KafkaConsumer<byte[], byte[]> consumer = KafkaFixture.consumer(GROUP)) {
            consumer.subscribe(List.of(TOPIC));
            int read = 0;
            for (int i = 0; i < 100 && read == 0; i++) {
                read += consumer.poll(Duration.ofMillis(200)).count();
            }
            assertThat(read).isEqualTo(1);
            consumer.commitSync();
        }
        KafkaFixture.produce(TOPIC, IntStream.range(0, 7).mapToObj(i -> KafkaFixture.Rec.of(KEY, VALUE + i)).toList());
    }

    private String diagnostics(String cluster) {
        return clusterPath(cluster) + "/diagnostics";
    }

    private JsonNode await(String path) {
        Instant deadline = Instant.now().plusSeconds(60);
        while (true) {
            JsonNode report = get(path).json();
            if (!"RUNNING".equals(report.get("status").asString())) {
                return report;
            }
            assertThat(Instant.now()).isBefore(deadline);
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Test
    void aReportFindsTheStoppedGroupAndHoldsNoRecordContent() {
        String cluster = registerKafka();
        Response started = post(diagnostics(cluster), null);
        assertThat(started.status()).as(started.body()).isEqualTo(202);
        assertThat(started.json().get("status").asString()).isEqualTo("RUNNING");
        String id = started.json().get("id").asString();
        assertThat(started.header("Location")).isEqualTo(diagnostics(cluster) + "/" + id);

        // A second start while the first is still collecting.
        Response second = post(diagnostics(cluster), null);
        assertThat(second.status()).as(second.body()).isEqualTo(409);

        JsonNode report = await(diagnostics(cluster) + "/" + id);
        assertThat(report.get("status").asString()).as(report.toString()).isEqualTo("DONE");
        assertThat(report.get("model").get("used").asBoolean()).isFalse();
        assertThat(report.get("model").get("reason").asString()).isEqualTo("no model configured");
        assertThat(report.get("startedBy").asString()).isEqualTo(localOwner().email);
        JsonNode finding = null;
        for (JsonNode f : report.get("findings")) {
            if (f.get("ruleId").asString().equals("lag-without-members")
                    && f.get("title").asString().contains(GROUP)) {
                finding = f;
            }
        }
        assertThat(finding).as(report.get("findings").toString()).isNotNull();
        assertThat(finding.get("runbook").asString()).isEqualTo("lag-without-members");
        assertThat(finding.get("explainedBy").isNull()).as("nothing explains an empty group").isTrue();
        assertThat(finding.get("evidence").toString())
                .contains("\"metric\":\"total-lag\",\"value\":\"7\"")
                .contains("\"topic\":\"" + TOPIC + "\",\"partition\":0");

        String stored = ownerTx(workspaceId("local"), j -> j.sql("select snapshot::text || findings::text"
                        + " from diagnostic_reports where id = :id").param("id", UUID.fromString(id))
                .query(String.class).single());
        assertThat(stored).contains(TOPIC).doesNotContain("DIAG-SECRET");

        JsonNode page = get(diagnostics(cluster)).json();
        assertThat(page.get("items")).hasSize(1);
        assertThat(page.get("items").get(0).get("counts").get("warning").asInt()).isPositive();
        assertThat(page.get("items").get(0).has("snapshot")).isFalse();

        List<String> actions = ownerTx(workspaceId("local"), j -> j.sql(
                "select action from audit_events where target = :id order by id").param("id", id).query(String.class).list());
        assertThat(actions).containsExactly("diagnostics.started", "diagnostics.finished");
    }

    @Test
    void rolesAndWorkspacesAreEnforced() {
        String cluster = registerKafka();
        String id = post(diagnostics(cluster), null).json().get("id").asString();
        await(diagnostics(cluster) + "/" + id);

        Client viewer = userIn("local", "viewer");
        assertThat(viewer.post(diagnostics(cluster), null).status()).isEqualTo(403);
        assertThat(viewer.get(diagnostics(cluster)).status()).isEqualTo(200);
        assertThat(viewer.get(diagnostics(cluster) + "/" + id).status()).isEqualTo(200);

        Tenant other = newTenant();
        String foreign = "/api/v1/workspaces/" + other.slug() + "/clusters/" + cluster + "/diagnostics";
        assertThat(other.owner().get(foreign).status()).isEqualTo(404);
        assertThat(other.owner().get(foreign + "/" + id).status()).isEqualTo(404);
        assertThat(other.owner().post(foreign, null).status()).isEqualTo(404);
        assertThat(other.owner().get(diagnostics(cluster)).status()).isEqualTo(404);
        UUID otherId = workspaceId(other.slug());
        assertThat(appCount(otherId, "select count(*) from diagnostic_reports", null)).isZero();
        assertThat(appCount(null, "select count(*) from diagnostic_reports", null)).isZero();

        // A report is only found under its own cluster.
        String another = registerKafka();
        assertThat(get(diagnostics(another) + "/" + id).status()).isEqualTo(404);
        assertThat(get(diagnostics(cluster) + "/not-a-uuid").status()).isEqualTo(404);
    }

    @Test
    void aWorkspaceRunsAtMostTwoAtOnceAndAbandonedRunsStopCounting() {
        Tenant t = newTenant();
        String base = "/api/v1/workspaces/" + t.slug() + "/clusters";
        List<String> ids = IntStream.range(0, 3).mapToObj(i -> t.owner().post(base, JSON.writeValueAsString(
                Map.of("name", "c" + i, "bootstrapServers", kafkaBootstrap()))).json().get("id").asString()).toList();
        UUID ws = workspaceId(t.slug());
        for (String cluster : ids.subList(0, 2)) {
            running(ws, cluster, Instant.now());
        }
        Response third = t.owner().post(base + "/" + ids.get(2) + "/diagnostics", null);
        assertThat(third.status()).as(third.body()).isEqualTo(409);
        assertThat(third.json().get("detail").asString()).contains("2 diagnostic reports");

        ownerTx(ws, j -> j.sql("update diagnostic_reports set started_at = now() - interval '1 hour'").update());
        assertThat(t.owner().post(base + "/" + ids.get(2) + "/diagnostics", null).status()).isEqualTo(202);
        long abandoned = ownerTx(ws, j -> j.sql("select count(*) from diagnostic_reports where status = 'FAILED'"
                + " and error = 'The collection did not finish.'").query(Long.class).single());
        assertThat(abandoned).isEqualTo(2);
    }

    private void running(UUID ws, String cluster, Instant startedAt) {
        ownerTx(ws, j -> j.sql("insert into diagnostic_reports (id, workspace_id, cluster_id, status, started_at,"
                        + " started_by, findings, model) values (:id, :ws, :c, 'RUNNING', :at, 'test', '[]', '{}')")
                .param("id", UUID.randomUUID()).param("ws", ws).param("c", UUID.fromString(cluster))
                .param("at", java.sql.Timestamp.from(startedAt)).update());
    }
}
