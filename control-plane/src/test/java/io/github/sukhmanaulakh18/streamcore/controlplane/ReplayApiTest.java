package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Replay planning, approval rules, idempotency, expiry and tenant isolation (ADR-0019, threat T-10). */
class ReplayApiTest extends ReplayTestBase {

    @Autowired
    ReplayService replays;

    /** 30 records: even ones carry a password and kind=even, odd ones kind=odd. Returns total payload bytes by offset. */
    private static long[] produceMixed(String topic) {
        List<KafkaFixture.Rec> recs = new ArrayList<>();
        long[] bytes = new long[30];
        for (int i = 0; i < 30; i++) {
            String key = "key-" + i;
            String value = i % 2 == 0
                    ? "{\"kind\":\"even\",\"n\":" + i + ",\"password\":\"hunter2-" + i + "\"}"
                    : "{\"kind\":\"odd\",\"n\":" + i + "}";
            bytes[i] = key.getBytes(StandardCharsets.UTF_8).length + value.getBytes(StandardCharsets.UTF_8).length;
            recs.add(KafkaFixture.Rec.of(key, value));
        }
        KafkaFixture.produce(topic, recs);
        return bytes;
    }

    private static long sum(long[] bytes, int from, int to, int step) {
        long s = 0;
        for (int i = from; i <= to; i += step) {
            s += bytes[i];
        }
        return s;
    }

    @Test
    void dryRunReportsExactCountBytesOffsetsAndRedactedSamplesAndWritesNothing() {
        String src = newTopic("rp-src", 1);
        String dst = newTopic("rp-dst", 1);
        long[] bytes = produceMixed(src);
        String cluster = registerSandboxKafka();

        Response r = plan(localOwner(), newKey(), body(cluster, src, 5, 24, null, cluster, dst, null));

        assertThat(r.status()).as(r.body()).isEqualTo(201);
        assertThat(r.header("Location")).endsWith("/replays/" + r.json().get("id").asString());
        JsonNode job = r.json();
        assertThat(job.get("status").asString()).isEqualTo("planned");
        JsonNode plan = job.get("plan");
        assertThat(plan.get("records").asLong()).isEqualTo(20);
        assertThat(plan.get("bytes").asLong()).isEqualTo(sum(bytes, 5, 24, 1));
        assertThat(plan.get("firstOffset").asLong()).isEqualTo(5);
        assertThat(plan.get("lastOffset").asLong()).isEqualTo(24);
        assertThat(plan.get("production").asBoolean()).isFalse();
        assertThat(plan.get("samples")).hasSize(20);
        assertThat(job.get("plan").toString()).doesNotContain("hunter2");
        assertThat(plan.get("samples").get(0).get("value").get("redacted").asBoolean()).isFalse(); // offset 5 is odd
        assertThat(plan.get("samples").get(1).get("value").get("redacted").asBoolean()).isTrue();
        assertThat(job.get("options").get("recordsPerSecond").asInt()).isEqualTo(500);
        assertThat(job.get("options").get("keepKeys").asBoolean()).isTrue();
        assertThat(job.get("options").get("keepTimestamps").asBoolean()).isFalse();
        assertThat(job.get("options").get("maxRecords").asInt()).isEqualTo(100000);
        assertThat(job.get("recordsDone").asLong()).isZero();
        assertThat(job.get("approvedBy").isNull()).isTrue();
        assertThat(job.get("requestedBy").get("email").asString()).isEqualTo(localOwner().email);
        assertThat(job.get("expiresAt").asString()).isNotBlank();
        assertThat(KafkaFixture.endOffset(dst, 0)).isZero();
        assertThat(actions(job.get("id").asString())).containsExactly("replay.planned");
    }

    @Test
    void filterIsAppliedToTheRedactedTextAndCountsOnlyMatches() {
        String src = newTopic("rp-flt", 1);
        String dst = newTopic("rp-flt-dst", 1);
        long[] bytes = produceMixed(src);
        String cluster = registerSandboxKafka();

        JsonNode plan = plan(localOwner(), newKey(), body(cluster, src, 0, 29, "even", cluster, dst, null)).json().get("plan");
        assertThat(plan.get("records").asLong()).isEqualTo(15);
        assertThat(plan.get("firstOffset").asLong()).isZero();
        assertThat(plan.get("lastOffset").asLong()).isEqualTo(28);
        assertThat(plan.get("bytes").asLong()).isEqualTo(sum(bytes, 0, 28, 2));

        // The secret value is redacted before matching, so it cannot be found by filtering; the redaction marker can.
        assertThat(plan(localOwner(), newKey(), body(cluster, src, 0, 29, "hunter2", cluster, dst, null)).status())
                .isEqualTo(422);
        assertThat(plan(localOwner(), newKey(), body(cluster, src, 0, 29, "[redacted]", cluster, dst, null))
                .json().get("plan").get("records").asLong()).isEqualTo(15);
    }

    @Test
    void sandboxTargetIsNotProductionAndOtherTargetsAre() {
        String src = newTopic("rp-prod", 1);
        String dst = newTopic("rp-prod-dst", 1);
        produceMixed(src);
        String sandbox = registerSandboxKafka();
        String production = registerKafka();

        assertThat(plan(localOwner(), newKey(), body(sandbox, src, 0, 3, null, sandbox, dst, null))
                .json().get("plan").get("production").asBoolean()).isFalse();
        assertThat(plan(localOwner(), newKey(), body(sandbox, src, 0, 3, null, production, dst, null))
                .json().get("plan").get("production").asBoolean()).isTrue();
    }

    @Test
    void invalidRequestsAreRejectedWithTheContractsStatusCodes() {
        String src = newTopic("rp-bad", 1);
        String dst = newTopic("rp-bad-dst", 1);
        KafkaFixture.produceNumbered(src, 10);
        String cluster = registerSandboxKafka();
        Client owner = localOwner();

        // 422: same cluster and topic, empty range, over the record cap, range starts before the earliest offset
        assertThat(plan(owner, newKey(), body(cluster, src, 0, 5, null, cluster, src, null)).status()).isEqualTo(422);
        assertThat(plan(owner, newKey(), body(cluster, src, 50, 60, null, cluster, dst, null)).status()).isEqualTo(422);
        Response over = plan(owner, newKey(), body(cluster, src, 0, 9, null, cluster, dst, opts("maxRecords", 5)));
        assertThat(over.status()).isEqualTo(422);
        assertThat(over.header("Content-Type")).startsWith("application/problem+json");
        KafkaFixture.deleteBefore(src, 0, 3);
        assertThat(plan(owner, newKey(), body(cluster, src, 0, 9, null, cluster, dst, null)).status()).isEqualTo(422);
        assertThat(plan(owner, newKey(), body(cluster, src, 3, 9, null, cluster, dst, null)).status()).isEqualTo(201);

        // 404: target topic missing (a replay never creates it), source topic missing, unknown cluster
        assertThat(plan(owner, newKey(), body(cluster, src, 3, 5, null, cluster, "no-such-topic-" + UUID.randomUUID(), null))
                .status()).isEqualTo(404);
        assertThat(KafkaFixture.topicNames()).noneMatch(n -> n.startsWith("no-such-topic-"));
        assertThat(plan(owner, newKey(), body(cluster, "missing-src-" + UUID.randomUUID(), 0, 5, null, cluster, dst, null))
                .status()).isEqualTo(404);
        assertThat(plan(owner, newKey(), body(UUID.randomUUID().toString(), src, 3, 5, null, cluster, dst, null)).status())
                .isEqualTo(404);

        // 400: bad ids, ranges and options, a missing or short Idempotency-Key
        assertThat(plan(owner, newKey(), body("not-a-uuid", src, 3, 5, null, cluster, dst, null)).status()).isEqualTo(400);
        assertThat(plan(owner, newKey(), body(cluster, src, 5, 3, null, cluster, dst, null)).status()).isEqualTo(400);
        assertThat(plan(owner, newKey(), body(cluster, src, 3, 5, null, cluster, dst, opts("recordsPerSecond", 10001)))
                .status()).isEqualTo(400);
        assertThat(plan(owner, newKey(), body(cluster, src, 3, 5, null, cluster, dst, opts("maxRecords", 1000001)))
                .status()).isEqualTo(400);
        assertThat(plan(owner, "short", body(cluster, src, 3, 5, null, cluster, dst, null)).status()).isEqualTo(400);
        assertThat(owner.post(REPLAYS, JSON.writeValueAsString(body(cluster, src, 3, 5, null, cluster, dst, null))).status())
                .isEqualTo(400);
        assertThat(owner.post(REPLAYS, "{\"source\":{}}").status()).isEqualTo(400);
        assertThat(plan(owner, newKey(), body(cluster, src, 3, 5, null, cluster, dst, opts("surprise", 1))).status())
                .isEqualTo(400);
    }

    @Test
    void sameIdempotencyKeyReturnsTheExistingJobEvenWhenTheBodyDiffers() {
        String src = newTopic("rp-idem", 1);
        String dst = newTopic("rp-idem-dst", 1);
        KafkaFixture.produceNumbered(src, 10);
        String cluster = registerSandboxKafka();
        String key = newKey();

        Response first = plan(localOwner(), key, body(cluster, src, 0, 4, null, cluster, dst, null));
        Response again = plan(localOwner(), key, body(cluster, src, 0, 9, null, cluster, dst, null));

        assertThat(first.status()).isEqualTo(201);
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.json().get("id").asString()).isEqualTo(first.json().get("id").asString());
        assertThat(again.json().get("plan").get("records").asLong()).isEqualTo(5);
        long jobs = ownerTx(workspaceId("local"), j -> j.sql("select count(*) from replay_jobs where idempotency_key = :k")
                .param("k", key).query(Long.class).single());
        assertThat(jobs).isEqualTo(1);
        assertThat(actions(first.json().get("id").asString())).containsExactly("replay.planned");
    }

    @Test
    void operatorMayApproveASandboxReplayButNotAProductionOne() {
        String src = newTopic("rp-appr", 1);
        String sandboxDst = newTopic("rp-appr-s", 1);
        String prodDst = newTopic("rp-appr-p", 1);
        KafkaFixture.produceNumbered(src, 10);
        String sandbox = registerSandboxKafka();
        String production = registerKafka();
        Client operator = userIn("local", "operator");
        Client admin = userIn("local", "admin");

        // sandbox: an operator plans and approves
        String s = planned(operator, body(sandbox, src, 0, 9, null, sandbox, sandboxDst, null));
        Response ok = operator.post(REPLAYS + "/" + s + "/approve", "{}");
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);
        assertThat(ok.json().get("status").asString()).isEqualTo("approved");
        assertThat(ok.json().get("approvedBy").get("email").asString()).isEqualTo(operator.email);
        awaitStatus(s, Duration.ofSeconds(30), "succeeded");
        assertThat(actions(s)).containsExactly("replay.planned", "replay.approved", "replay.started", "replay.succeeded");

        // production: operator refused; admin without or with the wrong confirmation refused; with it, runs
        String p = planned(operator, body(sandbox, src, 0, 9, null, production, prodDst, null));
        String path = REPLAYS + "/" + p + "/approve";
        assertThat(operator.post(path, "{\"confirmTopic\":\"" + prodDst + "\"}").status()).isEqualTo(403);
        assertThat(admin.post(path, null).status()).isEqualTo(403);
        assertThat(admin.post(path, "{}").status()).isEqualTo(403);
        assertThat(admin.post(path, "{\"confirmTopic\":\"" + src + "\"}").status()).isEqualTo(403);
        assertThat(admin.post(path, "{\"confirmTopic\":\"" + prodDst.toUpperCase() + "\"}").status()).isEqualTo(403);
        assertThat(job(p).get("status").asString()).isEqualTo("planned");
        assertThat(KafkaFixture.endOffset(prodDst, 0)).isZero();
        Response approved = admin.post(path, "{\"confirmTopic\":\"" + prodDst + "\"}");
        assertThat(approved.status()).as(approved.body()).isEqualTo(200);
        assertThat(approved.json().get("approvedBy").get("email").asString()).isEqualTo(admin.email);
        awaitStatus(p, Duration.ofSeconds(30), "succeeded");
        assertThat(KafkaFixture.endOffset(prodDst, 0)).isEqualTo(10);
        assertThat(actions(p)).containsExactly("replay.planned", "replay.approved", "replay.started", "replay.succeeded");
    }

    @Test
    void approvalFailsWith409WhenRetentionHasDeletedTheRange() {
        String src = newTopic("rp-ret", 1);
        String dst = newTopic("rp-ret-dst", 1);
        KafkaFixture.produceNumbered(src, 10);
        String cluster = registerSandboxKafka();
        String id = planned(localOwner(), body(cluster, src, 0, 9, null, cluster, dst, null));

        KafkaFixture.deleteBefore(src, 0, 5); // test setup standing in for retention

        Response r = post(REPLAYS + "/" + id + "/approve", "{}");
        assertThat(r.status()).as(r.body()).isEqualTo(409);
        assertThat(job(id).get("status").asString()).isEqualTo("planned");
        assertThat(KafkaFixture.endOffset(dst, 0)).isZero();
    }

    @Test
    void anExpiredPlanCannotBeApprovedAndIsMarkedExpired() {
        String src = newTopic("rp-exp", 1);
        String dst = newTopic("rp-exp-dst", 1);
        KafkaFixture.produceNumbered(src, 5);
        String cluster = registerSandboxKafka();
        String viaApprove = planned(localOwner(), body(cluster, src, 0, 4, null, cluster, dst, null));
        String viaSweep = planned(localOwner(), body(cluster, src, 0, 4, null, cluster, dst, null));
        String viaReject = planned(localOwner(), body(cluster, src, 0, 4, null, cluster, dst, null));
        for (String id : List.of(viaApprove, viaSweep, viaReject)) {
            ownerTx(workspaceId("local"), j -> j.sql("update replay_jobs set expires_at = now() - interval '1 minute' where id = :id")
                    .param("id", UUID.fromString(id)).update());
        }

        assertThat(post(REPLAYS + "/" + viaApprove + "/approve", "{}").status()).isEqualTo(409);
        assertThat(job(viaApprove).get("status").asString()).isEqualTo("expired");
        assertThat(actions(viaApprove)).containsExactly("replay.planned", "replay.expired");
        assertThat(post(REPLAYS + "/" + viaReject + "/reject", null).status()).isEqualTo(409);
        assertThat(job(viaReject).get("status").asString()).isEqualTo("expired");

        assertThat(replays.expireStale()).isGreaterThanOrEqualTo(1);
        assertThat(job(viaSweep).get("status").asString()).isEqualTo("expired");
        assertThat(actions(viaSweep)).containsExactly("replay.planned", "replay.expired");
        assertThat(replays.expireStale()).isZero();
        assertThat(post(REPLAYS + "/" + viaSweep + "/approve", "{}").status()).isEqualTo(409);
        assertThat(KafkaFixture.endOffset(dst, 0)).isZero();
    }

    @Test
    void rejectAndCancelFollowTheLifecycle() {
        String src = newTopic("rp-rej", 1);
        String dst = newTopic("rp-rej-dst", 1);
        KafkaFixture.produceNumbered(src, 5);
        String cluster = registerSandboxKafka();
        String id = planned(localOwner(), body(cluster, src, 0, 4, null, cluster, dst, null));

        assertThat(post(REPLAYS + "/" + id + "/cancel", null).status()).isEqualTo(409); // planned: reject instead
        Response rejected = post(REPLAYS + "/" + id + "/reject", null);
        assertThat(rejected.status()).isEqualTo(200);
        assertThat(rejected.json().get("status").asString()).isEqualTo("rejected");
        assertThat(post(REPLAYS + "/" + id + "/approve", "{}").status()).isEqualTo(409);
        assertThat(post(REPLAYS + "/" + id + "/reject", null).status()).isEqualTo(409);
        assertThat(post(REPLAYS + "/" + id + "/cancel", null).status()).isEqualTo(409);
        assertThat(actions(id)).containsExactly("replay.planned", "replay.rejected");
        assertThat(KafkaFixture.endOffset(dst, 0)).isZero();
    }

    @Test
    void jobsAreListedNewestFirstWithAStatusFilter() {
        String src = newTopic("rp-list", 1);
        String dst = newTopic("rp-list-dst", 1);
        KafkaFixture.produceNumbered(src, 5);
        String cluster = registerSandboxKafka();
        Tenant t = newTenant();
        assertThat(t.owner().get("/api/v1/workspaces/" + t.slug() + "/replays").json().get("items")).isEmpty();

        String a = planned(localOwner(), body(cluster, src, 0, 4, null, cluster, dst, null));
        String b = planned(localOwner(), body(cluster, src, 0, 4, null, cluster, dst, null));
        post(REPLAYS + "/" + a + "/reject", null);

        JsonNode planned = get(REPLAYS + "?status=planned&limit=200").json();
        List<String> ids = new ArrayList<>();
        planned.get("items").forEach(i -> ids.add(i.get("id").asString()));
        assertThat(ids).contains(b).doesNotContain(a);
        JsonNode rejected = get(REPLAYS + "?status=rejected&limit=200").json();
        assertThat(rejected.toString()).contains(a);
        JsonNode page = get(REPLAYS + "?limit=1").json();
        assertThat(page.get("items")).hasSize(1);
        assertThat(page.get("nextCursor").isNull()).isFalse();
        assertThat(get(REPLAYS + "?cursor=" + page.get("nextCursor").asString() + "&limit=1").status()).isEqualTo(200);
        assertThat(get(REPLAYS + "?status=bogus").status()).isEqualTo(400);
        assertThat(get(REPLAYS + "/not-a-uuid").status()).isEqualTo(404);
        assertThat(get(REPLAYS + "/" + UUID.randomUUID()).status()).isEqualTo(404);
    }

    @Test
    void anotherWorkspaceCannotSeeOrActOnAJobAndRowLevelSecurityHidesIt() {
        String src = newTopic("rp-iso", 1);
        String dst = newTopic("rp-iso-dst", 1);
        KafkaFixture.produceNumbered(src, 5);
        String cluster = registerSandboxKafka();
        String id = planned(localOwner(), body(cluster, src, 0, 4, null, cluster, dst, null));
        Tenant other = newTenant();
        String base = "/api/v1/workspaces/" + other.slug() + "/replays";
        Client o = other.owner();

        assertThat(o.get(base + "/" + id).status()).isEqualTo(404);
        assertThat(o.post(base + "/" + id + "/approve", "{}").status()).isEqualTo(404);
        assertThat(o.post(base + "/" + id + "/reject", null).status()).isEqualTo(404);
        assertThat(o.post(base + "/" + id + "/cancel", null).status()).isEqualTo(404);
        assertThat(o.get(base).json().get("items")).isEmpty();
        // a cluster of another workspace cannot be a source or a target either
        assertThat(o.send("POST", base, JSON.writeValueAsString(body(cluster, src, 0, 4, null, cluster, dst, null)),
                Map.of("Idempotency-Key", newKey())).status()).isEqualTo(404);
        // the same idempotency key in another workspace is a different key
        String key = newKey();
        assertThat(plan(localOwner(), key, body(cluster, src, 0, 4, null, cluster, dst, null)).status()).isEqualTo(201);
        assertThat(o.send("POST", base, JSON.writeValueAsString(body(cluster, src, 0, 4, null, cluster, dst, null)),
                Map.of("Idempotency-Key", key)).status()).isEqualTo(404);
        assertThat(job(id).get("status").asString()).isEqualTo("planned");

        // the database itself: no setting, no rows; another workspace's setting, no rows; the right one, the job
        String count = "select count(*) from replay_jobs where id = :id";
        UUID jobId = UUID.fromString(id);
        assertThat(appCount(null, count, jobId)).isZero();
        assertThat(appCount(workspaceId(other.slug()), count, jobId)).isZero();
        assertThat(appCount(workspaceId("local"), count, jobId)).isEqualTo(1);
    }

    @Test
    void theWorkerSettingOpensSelectOnlyAndOnlyWhenSet() {
        String src = newTopic("rp-wrk", 1);
        String dst = newTopic("rp-wrk-dst", 1);
        KafkaFixture.produceNumbered(src, 5);
        String cluster = registerSandboxKafka();
        String id = planned(localOwner(), body(cluster, src, 0, 4, null, cluster, dst, null));
        UUID jobId = UUID.fromString(id);

        // Without the setting the runtime role sees nothing and cannot change a row it cannot see.
        assertThat(appCount(null, "select count(*) from replay_jobs", null)).isZero();
        int blind = appTx(null, j -> j.sql("update replay_jobs set status = 'failed' where id = :id").param("id", jobId).update());
        assertThat(blind).isZero();
        // With the worker setting it can read every workspace's jobs, but still not update them.
        long visible = appTx(null, j -> {
            j.sql("select set_config('streamcore.replay_worker', 'on', true)").query((rs, i) -> 1).single();
            return j.sql("select count(*) from replay_jobs where id = :id").param("id", jobId).query(Long.class).single();
        });
        assertThat(visible).isEqualTo(1);
        int updated = appTx(null, j -> {
            j.sql("select set_config('streamcore.replay_worker', 'on', true)").query((rs, i) -> 1).single();
            return j.sql("update replay_jobs set status = 'failed' where id = :id").param("id", jobId).update();
        });
        assertThat(updated).isZero();
        assertThat(job(id).get("status").asString()).isEqualTo("planned");
    }

    @Test
    void personalDataInHeadersAndFailureReasonsIsMaskedWherePeopleReadEvents() {
        String src = "pii-" + UUID.randomUUID().toString().substring(0, 6) + ".dlq";
        String dst = src + "-out";
        KafkaFixture.createTopic(src, 1);
        KafkaFixture.createTopic(dst, 1);
        String reason = "Card declined for jane.doe@example.com phone +1 415 555 0134";
        String masked = "Card declined for [email] phone [phone]";
        KafkaFixture.produce(src, List.of(new KafkaFixture.Rec(0, "k".getBytes(StandardCharsets.UTF_8),
                "{\"note\":\"ask bob@example.org\",\"mobileNumber\":\"5550100\"}".getBytes(StandardCharsets.UTF_8),
                Map.of("kafka_dlt-exception-message", reason.getBytes(StandardCharsets.UTF_8)))));
        String cluster = registerKafka();

        Response events = get(clusterPath(cluster) + "/topics/" + src + "/events?partition=0");
        assertThat(events.status()).as(events.body()).isEqualTo(200);
        Response planned = plan(localOwner(), newKey(), body(cluster, src, 0, 0, null, cluster, dst, null));
        assertThat(planned.status()).as(planned.body()).isEqualTo(201);

        for (JsonNode event : List.of(events.json().get("items").get(0), planned.json().get("plan").get("samples").get(0))) {
            assertThat(event.get("dlq").get("exceptionMessage").asString()).isEqualTo(masked);
            assertThat(event.get("headers").get(0).get("value").get("text").asString()).isEqualTo(masked);
            assertThat(event.get("value").get("text").asString())
                    .isEqualTo("{\"note\":\"ask [email]\",\"mobileNumber\":\"[REDACTED]\"}");
        }
        assertThat(events.body() + planned.body()).doesNotContain("jane.doe", "555 0134", "bob@example", "5550100");
        // A content filter cannot probe for what is masked.
        assertThat(get(clusterPath(cluster) + "/topics/" + src + "/events?partition=0&filter=jane.doe").json()
                .get("items").size()).isZero();
    }

    @Test
    void deletingAClusterCancelsItsOpenReplaysAndIsRefusedWhileOneRuns() {
        String src = "del-" + UUID.randomUUID().toString().substring(0, 6);
        String dst = src + "-out";
        KafkaFixture.createTopic(src, 1);
        KafkaFixture.createTopic(dst, 1);
        KafkaFixture.produceNumbered(src, 3);
        String source = registerKafka();
        String other = registerKafka();
        String target = registerKafka();
        String name = get(clusterPath(source)).json().get("name").asString();
        List<String> ids = new ArrayList<>();
        for (String from : List.of(source, source, source, other)) {
            Response r = plan(localOwner(), newKey(), body(from, src, 0, 2, null, target, dst, null));
            assertThat(r.status()).as(r.body()).isEqualTo(201);
            ids.add(r.json().get("id").asString());
        }
        String planned = ids.get(0);
        String approved = ids.get(1);
        String running = ids.get(2);
        // A replay of another source that holds the target, so no worker claims the approved one during the test.
        String blocker = ids.get(3);
        UUID ws = workspaceId("local");
        setStatus(ws, blocker, "running");
        setStatus(ws, running, "running");
        setStatus(ws, approved, "approved");

        // Refused as the source and as the target of a running replay, and nothing changes.
        for (String cluster : List.of(source, target)) {
            Response refused = localOwner().delete(clusterPath(cluster));
            assertThat(refused.status()).as(refused.body()).isEqualTo(409);
            assertThat(refused.json().get("detail").asString()).contains("running");
        }
        assertThat(get(REPLAYS + "/" + planned).json().get("status").asString()).isEqualTo("planned");

        setStatus(ws, running, "succeeded");
        assertThat(localOwner().delete(clusterPath(source)).status()).isEqualTo(204);

        for (String id : List.of(planned, approved)) {
            JsonNode job = get(REPLAYS + "/" + id).json();
            assertThat(job.get("status").asString()).isEqualTo("cancelled");
            assertThat(job.get("error").asString()).isEqualTo("cluster deleted");
            assertThat(job.get("source").get("clusterName").asString()).isEqualTo(name);
            assertThat(job.get("target").has("clusterName")).isFalse();
        }
        JsonNode finished = get(REPLAYS + "/" + running).json();
        assertThat(finished.get("status").asString()).isEqualTo("succeeded");
        assertThat(finished.get("source").get("clusterName").asString()).isEqualTo(name);
        long audited = ownerTx(ws, j -> j.sql("select count(*) from audit_events where action = 'replay.cancelled'"
                + " and target in (:ids)").param("ids", List.of(planned, approved)).query(Long.class).single());
        assertThat(audited).isEqualTo(2);
        setStatus(ws, blocker, "cancelled");
    }

    /** As the owner role, past the lifecycle; a running job gets a live lease, as a worker would give it. */
    private static void setStatus(UUID ws, String id, String status) {
        ownerTx(ws, j -> j.sql("update replay_jobs set status = :status,"
                + " lease_owner = case when :status = 'running' then 'test' end,"
                + " lease_until = case when :status = 'running' then now() + interval '1 hour' end"
                + " where id = cast(:id as uuid)")
                .param("status", status).param("id", id).update());
    }
}
