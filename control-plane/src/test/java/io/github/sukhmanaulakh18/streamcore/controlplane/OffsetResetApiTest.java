package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetService;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Consumer group offset resets: the plan, the approval rules and what is written to Kafka (ADR-0038). */
class OffsetResetApiTest extends ReplayTestBase {

    private static final String RESETS = "/api/v1/workspaces/local/offset-resets";
    private static final String SETTINGS = "/api/v1/workspaces/local/settings";

    @Autowired
    OffsetResetService resets;

    @AfterEach
    void defaults() {
        assertThat(patch(SETTINGS, "{\"requireSecondApprover\":false}").status()).isEqualTo(200);
    }

    private static String newGroup() {
        return "reset-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** {@code count} records on partition 0 of a new topic with {@code partitions} partitions. */
    private static String topicWith(int partitions, int count) {
        String topic = newTopic("or", partitions);
        KafkaFixture.produceNumbered(topic, count);
        return topic;
    }

    private static Map<String, Object> request(String cluster, String group, String topic, Map<String, Object> target) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("clusterId", cluster);
        body.put("group", group);
        body.put("topic", topic);
        body.put("target", target);
        body.put("reason", "A poison record.");
        return body;
    }

    private static Response create(Client client, String key, Map<String, Object> body) {
        return client.send("POST", RESETS, JSON.writeValueAsString(body), Map.of("Idempotency-Key", key));
    }

    private JsonNode requested(Client client, Map<String, Object> body) {
        Response r = create(client, newKey(), body);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json();
    }

    private static Response approve(Client client, String id, String group) {
        return client.post(RESETS + "/" + id + "/approve",
                group == null ? "{}" : JSON.writeValueAsString(Map.of("confirmGroup", group)));
    }

    private static List<Long> row(JsonNode plan, int partition) {
        JsonNode p = plan.get("partitions").get(partition);
        return List.of(p.get("currentOffset").isNull() ? -1 : p.get("currentOffset").asLong(),
                p.get("newOffset").asLong(), p.get("skipped").asLong(), p.get("reread").asLong());
    }

    @Test
    void thePlanShowsWhatEachTargetSkipsAndReadsAgainClampedToThePartition() {
        String topic = newTopic("or-plan", 2);
        long base = 1_700_000_000_000L;
        var props = KafkaFixture.props();
        props.put("key.serializer", ByteArraySerializer.class.getName());
        props.put("value.serializer", ByteArraySerializer.class.getName());
        try (KafkaProducer<byte[], byte[]> producer = new KafkaProducer<>(props)) {
            for (int i = 0; i < 10; i++) {
                producer.send(new ProducerRecord<>(topic, 0, base + i * 1000L, null, new byte[] {1}));
            }
            producer.flush();
        }
        KafkaFixture.deleteBefore(topic, 0, 2);
        String group = newGroup();
        KafkaFixture.commit(group, topic, Map.of(0, 5L));
        String cluster = registerSandboxKafka();
        Client owner = localOwner();

        JsonNode earliest = requested(owner, request(cluster, group, topic, Map.of("kind", "earliest"))).get("plan");
        assertThat(earliest.get("partitions")).hasSize(2);
        assertThat(row(earliest, 0)).containsExactly(5L, 2L, 0L, 3L);
        assertThat(row(earliest, 1)).containsExactly(-1L, 0L, 0L, 0L);
        assertThat(earliest.get("reread").asLong()).isEqualTo(3);
        assertThat(earliest.get("production").asBoolean()).isFalse();

        assertThat(row(requested(owner, request(cluster, group, topic, Map.of("kind", "latest"))).get("plan"), 0))
                .containsExactly(5L, 10L, 5L, 0L);
        String at = Instant.ofEpochMilli(base + 6500).toString();
        JsonNode timed = requested(owner,
                request(cluster, group, topic, Map.of("kind", "timestamp", "timestamp", at))).get("plan");
        assertThat(row(timed, 0)).containsExactly(5L, 7L, 2L, 0L);
        // Nothing that recent: the end.
        assertThat(row(requested(owner, request(cluster, group, topic,
                Map.of("kind", "timestamp", "timestamp", "2099-01-01T00:00:00Z"))).get("plan"), 0))
                .containsExactly(5L, 10L, 5L, 0L);
        assertThat(row(requested(owner, request(cluster, group, topic,
                Map.of("kind", "offset", "offsets", Map.of("0", 999)))).get("plan"), 0))
                .containsExactly(5L, 10L, 5L, 0L);

        Map<String, Object> shift = request(cluster, group, topic, Map.of("kind", "shift", "shift", -100));
        shift.put("partitions", List.of(0));
        assertThat(row(requested(owner, shift).get("plan"), 0)).containsExactly(5L, 2L, 0L, 3L);
        // Partition 1 has no commit to shift from.
        assertThat(create(owner, newKey(), request(cluster, group, topic, Map.of("kind", "shift", "shift", 1)))
                .status()).isEqualTo(422);
        assertThat(KafkaFixture.committed(group, topic)).containsExactly(Map.entry(0, 5L));
    }

    @Test
    void badRequestsAreRefused() {
        String topic = topicWith(1, 3);
        String group = newGroup();
        KafkaFixture.commit(group, topic, Map.of(0, 1L));
        String cluster = registerSandboxKafka();
        Client owner = localOwner();
        Map<String, Object> latest = Map.of("kind", "latest");

        assertThat(create(owner, "short", request(cluster, group, topic, latest)).status()).isEqualTo(400);
        assertThat(create(owner, newKey(), request(cluster, group, topic, Map.of("kind", "nowhere"))).status())
                .isEqualTo(400);
        assertThat(create(owner, newKey(), request(cluster, group, topic, Map.of("kind", "shift", "shift", 0)))
                .status()).isEqualTo(400);
        assertThat(create(owner, newKey(), request(cluster, group, topic, Map.of("kind", "timestamp"))).status())
                .isEqualTo(400);
        assertThat(create(owner, newKey(), request(cluster, "no-such-group", topic, latest)).status()).isEqualTo(404);
        assertThat(create(owner, newKey(), request(cluster, group, "no-such-topic", latest)).status()).isEqualTo(404);
        Map<String, Object> missing = request(cluster, group, topic, latest);
        missing.put("partitions", List.of(7));
        assertThat(create(owner, newKey(), missing).status()).isEqualTo(400);
        assertThat(create(userIn("local", "viewer"), newKey(), request(cluster, group, topic, latest)).status())
                .isEqualTo(403);
    }

    @Test
    void approvalAppliesThePlanToAnEmptyGroupAndAuditsEveryStep() {
        String topic = topicWith(2, 8);
        String group = newGroup();
        KafkaFixture.commit(group, topic, Map.of(0, 2L));
        String cluster = registerSandboxKafka();
        Client operator = userIn("local", "operator");
        String key = newKey();
        Map<String, Object> body = request(cluster, group, topic, Map.of("kind", "latest"));
        Response first = create(operator, key, body);
        assertThat(first.status()).as(first.body()).isEqualTo(201);
        String id = first.json().get("id").asString();
        Response again = create(operator, key, request(cluster, group, topic, Map.of("kind", "earliest")));
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.json().get("id").asString()).isEqualTo(id);
        assertThat(KafkaFixture.committed(group, topic)).containsExactly(Map.entry(0, 2L));

        Response r = approve(operator, id, null);

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("status").asString()).as(r.body()).isEqualTo("applied");
        assertThat(r.json().get("approvedBy").get("email").asString()).isEqualTo(operator.email);
        assertThat(KafkaFixture.committed(group, topic)).containsExactly(Map.entry(0, 8L), Map.entry(1, 0L));
        assertThat(actions(id)).containsExactly("offset_reset.requested", "offset_reset.approved",
                "offset_reset.applied");
        String partitions = ownerTx(workspaceId("local"), j -> j.sql("select details ->> 'partitions' from audit_events"
                + " where target = :t and action = 'offset_reset.applied'").param("t", id).query(String.class).single());
        assertThat(partitions).isEqualTo("2");
        assertThat(approve(operator, id, null).status()).isEqualTo(409);
        assertThat(get(RESETS + "?status=applied&limit=200").body()).contains(id);
        assertThat(get(RESETS + "?status=nope").status()).isEqualTo(400);
        assertThat(userIn("local", "viewer").get(RESETS + "/" + id).status()).isEqualTo(200);
    }

    @Test
    void aGroupWithMembersFailsAndKeepsItsOffsets() {
        String topic = topicWith(1, 5);
        String group = newGroup();
        String cluster = registerSandboxKafka();
        try (KafkaConsumer<byte[], byte[]> consumer = KafkaFixture.consumer(group)) {
            consumer.subscribe(List.of(topic));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (consumer.assignment().isEmpty() && System.nanoTime() < deadline) {
                consumer.poll(Duration.ofMillis(200));
            }
            consumer.commitSync(Map.of(new org.apache.kafka.common.TopicPartition(topic, 0),
                    new org.apache.kafka.clients.consumer.OffsetAndMetadata(1)));
            String id = requested(localOwner(), request(cluster, group, topic, Map.of("kind", "latest")))
                    .get("id").asString();

            Response r = approve(localOwner(), id, null);

            assertThat(r.status()).as(r.body()).isEqualTo(200);
            assertThat(r.json().get("status").asString()).isEqualTo("failed");
            assertThat(r.json().get("error").asString())
                    .isEqualTo("The group has 1 active members; stop them first.");
            assertThat(KafkaFixture.committed(group, topic)).containsExactly(Map.entry(0, 1L));
            assertThat(actions(id)).containsExactly("offset_reset.requested", "offset_reset.approved",
                    "offset_reset.failed");
        }
    }

    @Test
    void offsetsThatMovedSinceThePlanRefuseTheApprovalAndStayPending() {
        String topic = topicWith(1, 5);
        String group = newGroup();
        KafkaFixture.commit(group, topic, Map.of(0, 1L));
        String cluster = registerSandboxKafka();
        String id = requested(localOwner(), request(cluster, group, topic, Map.of("kind", "latest")))
                .get("id").asString();
        KafkaFixture.commit(group, topic, Map.of(0, 3L));

        Response r = approve(localOwner(), id, null);

        assertThat(r.status()).as(r.body()).isEqualTo(409);
        assertThat(r.body()).contains("offsets changed since this plan");
        assertThat(get(RESETS + "/" + id).json().get("status").asString()).isEqualTo("pending");
        assertThat(KafkaFixture.committed(group, topic)).containsExactly(Map.entry(0, 3L));
        assertThat(localOwner().post(RESETS + "/" + id + "/reject", null).json().get("status").asString())
                .isEqualTo("rejected");
        assertThat(localOwner().post(RESETS + "/" + id + "/cancel", null).status()).isEqualTo(409);
        assertThat(actions(id)).containsExactly("offset_reset.requested", "offset_reset.rejected");
    }

    @Test
    void aProductionResetNeedsAnAdminTheGroupNameAndWhenRequiredASecondOne() {
        String topic = topicWith(1, 5);
        String group = newGroup();
        KafkaFixture.commit(group, topic, Map.of(0, 1L));
        String cluster = registerKafka();
        assertThat(patch(SETTINGS, "{\"requireSecondApprover\":true}").status()).isEqualTo(200);
        Client planner = userIn("local", "admin");
        JsonNode reset = requested(planner, request(cluster, group, topic, Map.of("kind", "latest")));
        assertThat(reset.get("plan").get("production").asBoolean()).isTrue();
        String id = reset.get("id").asString();

        assertThat(approve(userIn("local", "operator"), id, group).status()).isEqualTo(403);
        assertThat(approve(userIn("local", "admin"), id, "wrong").status()).isEqualTo(403);
        assertThat(approve(newClient().bearer(apiKey(localOwner(), "local", "admin")), id, group).status())
                .isEqualTo(403);
        Response own = approve(planner, id, group);
        assertThat(own.status()).isEqualTo(403);
        assertThat(own.body()).contains("second admin");
        assertThat(KafkaFixture.committed(group, topic)).containsExactly(Map.entry(0, 1L));

        Response other = approve(userIn("local", "admin"), id, group);

        assertThat(other.json().get("status").asString()).as(other.body()).isEqualTo("applied");
        assertThat(KafkaFixture.committed(group, topic)).containsExactly(Map.entry(0, 5L));
    }

    @Test
    void anOverduePendingRequestExpiresAndCannotBeApproved() {
        String topic = topicWith(1, 5);
        String group = newGroup();
        KafkaFixture.commit(group, topic, Map.of(0, 1L));
        String cluster = registerSandboxKafka();
        String id = requested(localOwner(), request(cluster, group, topic, Map.of("kind", "latest")))
                .get("id").asString();
        String cancelled = requested(localOwner(), request(cluster, group, topic, Map.of("kind", "latest")))
                .get("id").asString();
        assertThat(localOwner().post(RESETS + "/" + cancelled + "/cancel", null).json().get("status").asString())
                .isEqualTo("cancelled");
        ownerTx(workspaceId("local"), j -> j.sql("update offset_resets set expires_at = now() - interval '1 minute'"
                + " where id = cast(:id as uuid)").param("id", id).update());

        resets.expireStale();

        assertThat(get(RESETS + "/" + id).json().get("status").asString()).isEqualTo("expired");
        assertThat(approve(localOwner(), id, null).status()).isEqualTo(409);
        assertThat(actions(id)).containsExactly("offset_reset.requested", "offset_reset.expired");
        assertThat(KafkaFixture.committed(group, topic)).containsExactly(Map.entry(0, 1L));
    }

    /** A process that stopped between approving and recording the outcome leaves no request approved for ever. */
    @Test
    void anApplyThatWasLostEndsAsFailed() {
        String topic = topicWith(1, 5);
        String group = newGroup();
        KafkaFixture.commit(group, topic, Map.of(0, 1L));
        String cluster = registerSandboxKafka();
        String id = requested(localOwner(), request(cluster, group, topic, Map.of("kind", "latest")))
                .get("id").asString();
        ownerTx(workspaceId("local"), j -> j.sql("update offset_resets set status = 'approved',"
                + " updated_at = now() - interval '1 hour' where id = cast(:id as uuid)").param("id", id).update());

        resets.expireStale();

        JsonNode reset = get(RESETS + "/" + id).json();
        assertThat(reset.get("status").asString()).isEqualTo("failed");
        assertThat(reset.get("error").asString()).contains("stopped while applying");
    }

    @Test
    void deletingTheClusterCancelsPendingRequestsAndKeepsItsName() {
        String topic = topicWith(1, 2);
        String group = newGroup();
        KafkaFixture.commit(group, topic, Map.of(0, 0L));
        String cluster = registerSandboxKafka();
        String id = requested(localOwner(), request(cluster, group, topic, Map.of("kind", "latest")))
                .get("id").asString();

        assertThat(localOwner().delete(clusterPath(cluster)).status()).isEqualTo(204);

        JsonNode reset = get(RESETS + "/" + id).json();
        assertThat(reset.get("status").asString()).isEqualTo("cancelled");
        assertThat(reset.get("clusterName").asString()).isNotBlank();
    }
}
