package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.common.config.ConfigResource;
import org.junit.jupiter.api.Test;

/** Creating a topic (ADR-0032): validation, who may, the audit record, and that Kafka really has it. */
class TopicCreateApiTest extends IntegrationTestBase {

    private static String name() {
        return "created-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static Map<String, Object> body(String name, int partitions, int replication) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("partitions", partitions);
        body.put("replicationFactor", replication);
        return body;
    }

    private Response create(Client client, String cluster, Map<String, Object> body) {
        return client.post(clusterPath(cluster) + "/topics", JSON.writeValueAsString(body));
    }

    @Test
    void theTopicExistsOnKafkaWithItsSettingsAndIsAudited() throws Exception {
        String cluster = registerSandboxKafka();
        String topic = name();
        Map<String, Object> body = body(topic, 3, 1);
        body.put("configs", Map.of("retention.ms", "3600000", "cleanup.policy", "compact"));

        Response r = create(userIn("local", "operator"), cluster, body);

        assertThat(r.status()).as(r.body()).isEqualTo(201);
        assertThat(r.json().get("partitionCount").asInt()).isEqualTo(3);
        try (Admin admin = KafkaFixture.admin()) {
            TopicDescription made = admin.describeTopics(List.of(topic)).allTopicNames().get().get(topic);
            assertThat(made.partitions()).hasSize(3);
            ConfigResource resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
            var config = admin.describeConfigs(List.of(resource)).all().get().get(resource);
            assertThat(config.get("retention.ms").value()).isEqualTo("3600000");
            assertThat(config.get("cleanup.policy").value()).isEqualTo("compact");
        }
        var events = get("/api/v1/workspaces/local/audit-events?action=topic.created").json().get("items");
        assertThat(events.get(0).get("target").asString()).isEqualTo(topic);
        assertThat(events.get(0).get("details").get("production").asBoolean()).isFalse();
        assertThat(events.get(0).get("details").get("partitions").asInt()).isEqualTo(3);

        Response again = create(localOwner(), cluster, body(topic, 1, 1));
        assertThat(again.status()).as(again.body()).isEqualTo(409);
    }

    @Test
    void badNamesLimitsAndConfigsAreRefusedAndNothingIsCreated() {
        String cluster = registerSandboxKafka();
        var before = KafkaFixture.topicNames();
        for (String bad : new String[] {"", ".", "..", "__mine", "has space", "slash/name", "a".repeat(250)}) {
            assertThat(create(localOwner(), cluster, body(bad, 1, 1)).status()).as(bad).isEqualTo(400);
        }
        for (Map<String, Object> bad : List.of(body(name(), 0, 1), body(name(), 101, 1), body(name(), 1, 0),
                body(name(), 1, 2))) {
            assertThat(create(localOwner(), cluster, bad).status()).as(bad.toString()).isEqualTo(400);
        }
        for (Map<String, String> configs : List.of(Map.of("min.insync.replicas", "1"), Map.of("retention.ms", "0"),
                Map.of("retention.ms", "soon"), Map.of("cleanup.policy", "shred"))) {
            Map<String, Object> body = body(name(), 1, 1);
            body.put("configs", configs);
            assertThat(create(localOwner(), cluster, body).status()).as(configs.toString()).isEqualTo(400);
        }
        assertThat(KafkaFixture.topicNames()).isEqualTo(before);
    }

    @Test
    void aViewerCannotAndAMachineCredentialCanOnASandbox() {
        String cluster = registerSandboxKafka();
        assertThat(create(userIn("local", "viewer"), cluster, body(name(), 1, 1)).status()).isEqualTo(403);
        Client key = newClient().bearer(apiKey(localOwner(), "local", "operator"));
        assertThat(create(key, cluster, body(name(), 1, 1)).status()).isEqualTo(201);
    }

    @Test
    void aProductionClusterNeedsAnAdminInTheConsoleAndTheTypedName() {
        String cluster = registerKafka();
        var before = KafkaFixture.topicNames();
        String topic = name();
        Map<String, Object> confirmed = body(topic, 1, 1);
        confirmed.put("confirmTopic", topic);

        assertThat(create(userIn("local", "operator"), cluster, confirmed).status()).isEqualTo(403);
        Client key = newClient().bearer(apiKey(localOwner(), "local", "admin"));
        assertThat(create(key, cluster, confirmed).status()).isEqualTo(403);
        Response token = localOwner().post("/api/v1/workspaces/local/tokens", "{\"name\":\"t\",\"role\":\"admin\"}");
        assertThat(token.status()).as(token.body()).isEqualTo(201);
        assertThat(create(newClient().bearer(token.json().get("token").asString()), cluster, confirmed).status())
                .isEqualTo(403);
        Client admin = userIn("local", "admin");
        assertThat(create(admin, cluster, body(topic, 1, 1)).status()).isEqualTo(403);
        Map<String, Object> wrong = body(topic, 1, 1);
        wrong.put("confirmTopic", topic + "x");
        assertThat(create(admin, cluster, wrong).status()).isEqualTo(403);
        assertThat(KafkaFixture.topicNames()).isEqualTo(before);

        Response r = create(admin, cluster, confirmed);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        assertThat(KafkaFixture.topicNames()).contains(topic);
    }

    @Test
    void creationIsRateLimitedPerWorkspace() {
        Tenant t = newTenant();
        Response cluster = t.owner().post("/api/v1/workspaces/" + t.slug() + "/clusters", JSON.writeValueAsString(
                Map.of("name", "s", "bootstrapServers", kafkaBootstrap(), "isSandbox", true)));
        assertThat(cluster.status()).isEqualTo(201);
        String path = "/api/v1/workspaces/" + t.slug() + "/clusters/" + cluster.json().get("id").asString() + "/topics";
        for (int i = 0; i < 10; i++) {
            assertThat(t.owner().post(path, JSON.writeValueAsString(body(name(), 1, 1))).status()).isEqualTo(201);
        }
        Response limited = t.owner().post(path, JSON.writeValueAsString(body(name(), 1, 1)));
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.header("Retry-After")).isNotNull();
    }
}
