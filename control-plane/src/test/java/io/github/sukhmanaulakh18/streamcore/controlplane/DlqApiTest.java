package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** DLQ marking, the naming convention, the DLQ list and decoded DLQ headers on events (ADR-0019). */
class DlqApiTest extends IntegrationTestBase {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private Map<String, String> dlqByName(String cluster, String prefix) {
        JsonNode items = get(clusterPath(cluster) + "/topics?limit=200&q=" + prefix).json().get("items");
        Map<String, String> out = new LinkedHashMap<>();
        items.forEach(t -> out.put(t.get("name").asString(), t.get("dlq").asString()));
        return out;
    }

    @Test
    void topicDetailCarriesTheSameDlqStateAsTheList() {
        String p = "td" + UUID.randomUUID().toString().substring(0, 6);
        String byName = p + "-orders.dlq";
        String plain = p + "-orders";
        KafkaFixture.createTopic(byName, 1);
        KafkaFixture.createTopic(plain, 1);
        String cluster = registerKafka();
        assertThat(get(clusterPath(cluster) + "/topics/" + byName).json().get("dlq").asString()).isEqualTo("convention");
        assertThat(get(clusterPath(cluster) + "/topics/" + plain).json().get("dlq").asString()).isEqualTo("no");
        assertThat(localOwner().send("PUT", clusterPath(cluster) + "/topics/" + plain + "/settings", "{\"dlq\":true}").status())
                .isEqualTo(200);
        assertThat(get(clusterPath(cluster) + "/topics/" + plain).json().get("dlq").asString()).isEqualTo("marked");
        assertThat(dlqByName(cluster, p)).containsEntry(plain, "marked");
    }

    @Test
    void theNameConventionIsExactlyTheFourListedSuffixesAndIsCaseSensitive() {
        String p = "dq" + UUID.randomUUID().toString().substring(0, 6);
        Map<String, String> expected = new LinkedHashMap<>();
        for (String suffix : List.of(".dlq", "-dlq", ".DLT", "-dlt")) {
            expected.put(p + "-orders" + suffix, "convention");
        }
        for (String suffix : List.of(".DLQ", "-DLQ", ".dlt", "-DLT", ".dlq.old", "")) {
            expected.put(p + "-orders" + suffix, "no");
        }
        expected.keySet().forEach(n -> KafkaFixture.createTopic(n, 1));
        String cluster = registerKafka();

        assertThat(dlqByName(cluster, p)).isEqualTo(expected);
    }

    @Test
    void anAdminMarkOverridesTheConventionAndNullGoesBack() {
        String p = "dm" + UUID.randomUUID().toString().substring(0, 6);
        String plain = p + "-failed-events";
        String named = p + "-orders.dlq";
        KafkaFixture.createTopic(plain, 1);
        KafkaFixture.createTopic(named, 1);
        String cluster = registerKafka();
        String base = clusterPath(cluster) + "/topics/";

        Response mark = localOwner().put(base + plain + "/settings", "{\"dlq\":true}");
        assertThat(mark.status()).as(mark.body()).isEqualTo(200);
        assertThat(mark.json().get("dlq").asBoolean()).isTrue();
        assertThat(localOwner().put(base + named + "/settings", "{\"dlq\":false}").status()).isEqualTo(200);
        assertThat(dlqByName(cluster, p)).containsEntry(plain, "marked").containsEntry(named, "no");

        JsonNode list = get(clusterPath(cluster) + "/dlqs").json();
        assertThat(list.propertyNames()).containsExactly("items");
        List<JsonNode> mine = new ArrayList<>();
        list.get("items").forEach(t -> {
            if (t.get("name").asString().startsWith(p)) {
                mine.add(t);
            }
        });
        assertThat(mine).hasSize(1);
        assertThat(mine.get(0).get("name").asString()).isEqualTo(plain);
        assertThat(mine.get(0).get("dlq").asString()).isEqualTo("marked");

        Response back = localOwner().put(base + plain + "/settings", "{\"dlq\":null}");
        assertThat(back.status()).isEqualTo(200);
        assertThat(back.json().get("dlq").isNull()).isTrue();
        assertThat(localOwner().put(base + named + "/settings", "{\"dlq\":null}").status()).isEqualTo(200);
        assertThat(dlqByName(cluster, p)).containsEntry(plain, "no").containsEntry(named, "convention");

        List<String> names = new ArrayList<>();
        get(clusterPath(cluster) + "/dlqs").json().get("items").forEach(t -> names.add(t.get("name").asString()));
        assertThat(names).isSorted().contains(named).doesNotContain(plain);
        assertThat(names).allMatch(n -> !n.startsWith("__"));
        long audited = ownerTx(workspaceId("local"), j -> j.sql(
                "select count(*) from audit_events where action = 'topic.settings_changed' and target = :t")
                .param("t", cluster + "/" + plain).query(Long.class).single());
        assertThat(audited).isEqualTo(2);
    }

    @Test
    void settingsAreAdminOnlyValidatedAndTenantScoped() {
        String topic = "ds-" + UUID.randomUUID().toString().substring(0, 8);
        KafkaFixture.createTopic(topic, 1);
        String cluster = registerKafka();
        String path = clusterPath(cluster) + "/topics/" + topic + "/settings";

        assertThat(userIn("local", "operator").put(path, "{\"dlq\":true}").status()).isEqualTo(403);
        assertThat(userIn("local", "viewer").put(path, "{\"dlq\":true}").status()).isEqualTo(403);
        assertThat(localOwner().put(path, "{}").status()).isEqualTo(400);
        assertThat(localOwner().put(path, "{\"dlq\":\"yes\"}").status()).isEqualTo(400);
        assertThat(localOwner().put(path, "{\"dlq\":true,\"x\":1}").status()).isEqualTo(400);
        assertThat(localOwner().put(path, "[]").status()).isEqualTo(400);
        assertThat(localOwner().put(clusterPath(cluster) + "/topics/nope-" + UUID.randomUUID() + "/settings",
                "{\"dlq\":true}").status()).isEqualTo(404);
        assertThat(localOwner().put(clusterPath(UUID.randomUUID().toString()) + "/topics/" + topic + "/settings",
                "{\"dlq\":true}").status()).isEqualTo(404);

        Tenant other = newTenant();
        String otherBase = "/api/v1/workspaces/" + other.slug() + "/clusters/" + cluster;
        assertThat(other.owner().put(otherBase + "/topics/" + topic + "/settings", "{\"dlq\":true}").status()).isEqualTo(404);
        assertThat(other.owner().get(otherBase + "/dlqs").status()).isEqualTo(404);

        assertThat(localOwner().put(path, "{\"dlq\":true}").status()).isEqualTo(200);
        long rows = ownerTx(workspaceId("local"), j -> j.sql("select count(*) from topic_settings where topic = :t")
                .param("t", topic).query(Long.class).single());
        assertThat(rows).isEqualTo(1);
        // row-level security: invisible without the workspace setting and from another workspace
        assertThat(appCount(null, "select count(*) from topic_settings", null)).isZero();
        assertThat(appCount(workspaceId(other.slug()), "select count(*) from topic_settings", null)).isZero();
        // forgetting the cluster forgets its settings
        assertThat(delete(clusterPath(cluster)).status()).isEqualTo(204);
        long left = ownerTx(workspaceId("local"), j -> j.sql("select count(*) from topic_settings where topic = :t")
                .param("t", topic).query(Long.class).single());
        assertThat(left).isZero();
    }

    @Test
    void eventsCarryDecodedDlqHeadersInBothEncodingsAndAreRedacted() {
        String topic = "de-" + UUID.randomUUID().toString().substring(0, 8);
        KafkaFixture.createTopic(topic, 1);
        String cluster = registerKafka();
        String longMessage = "x".repeat(10_000);
        List<KafkaFixture.Rec> recs = new ArrayList<>();
        recs.add(KafkaFixture.Rec.of("none", "no headers"));
        recs.add(new KafkaFixture.Rec(0, utf8("spring-binary"), utf8("v"), Map.of(
                "kafka_dlt-exception-message", utf8("boom"),
                "kafka_dlt-exception-fqcn", utf8("java.lang.IllegalStateException"),
                "kafka_dlt-original-topic", utf8("orders"),
                "kafka_dlt-original-partition", ByteBuffer.allocate(4).putInt(3).array(),
                "kafka_dlt-original-offset", ByteBuffer.allocate(8).putLong(12_345_678_901L).array())));
        recs.add(new KafkaFixture.Rec(0, utf8("spring-text"), utf8("v"), Map.of(
                "kafka_dlt-exception-message", utf8("bad"),
                "kafka_dlt-original-topic", utf8("payments"),
                "kafka_dlt-original-partition", utf8("7"),
                "kafka_dlt-original-offset", utf8("42"))));
        recs.add(new KafkaFixture.Rec(0, utf8("plain"), utf8("v"), Map.of(
                "x-exception-message", utf8("plain failure"),
                "x-original-topic", utf8("t"),
                "x-original-partition", utf8("1"),
                "x-original-offset", utf8("9"))));
        recs.add(new KafkaFixture.Rec(0, utf8("secret"), utf8("v"), Map.of(
                "kafka_dlt-exception-message", utf8("{\"error\":\"bad\",\"password\":\"hunter2\"}"))));
        recs.add(new KafkaFixture.Rec(0, utf8("long"), utf8("v"), Map.of("x-exception-message", utf8(longMessage))));
        recs.add(new KafkaFixture.Rec(0, utf8("other"), utf8("v"), Map.of("trace-id", utf8("abc"))));
        KafkaFixture.produce(topic, recs);

        JsonNode items = get(clusterPath(cluster) + "/topics/" + topic + "/events?partition=0&limit=50").json().get("items");

        assertThat(items.get(0).get("dlq").isNull()).isTrue();
        JsonNode binary = items.get(1).get("dlq");
        assertThat(binary.get("exceptionMessage").asString()).isEqualTo("boom");
        assertThat(binary.get("exceptionClass").asString()).isEqualTo("java.lang.IllegalStateException");
        assertThat(binary.get("originalTopic").asString()).isEqualTo("orders");
        assertThat(binary.get("originalPartition").asInt()).isEqualTo(3);
        assertThat(binary.get("originalOffset").asLong()).isEqualTo(12_345_678_901L);
        JsonNode text = items.get(2).get("dlq");
        assertThat(text.get("originalPartition").asInt()).isEqualTo(7);
        assertThat(text.get("originalOffset").asLong()).isEqualTo(42);
        assertThat(text.get("exceptionClass").isNull()).isTrue();
        JsonNode plain = items.get(3).get("dlq");
        assertThat(plain.get("exceptionMessage").asString()).isEqualTo("plain failure");
        assertThat(plain.get("originalTopic").asString()).isEqualTo("t");
        assertThat(plain.get("originalPartition").asInt()).isEqualTo(1);
        assertThat(plain.get("originalOffset").asLong()).isEqualTo(9);
        String redacted = items.get(4).get("dlq").get("exceptionMessage").asString();
        assertThat(redacted).contains("[REDACTED]").doesNotContain("hunter2");
        assertThat(items.get(5).get("dlq").get("exceptionMessage").asString().length()).isLessThanOrEqualTo(4096);
        assertThat(items.get(6).get("dlq").isNull()).isTrue();
        assertThat(items.get(0).propertyNames()).contains("dlq");
    }
}
