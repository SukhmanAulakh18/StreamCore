package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayWorker;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.kafka.clients.admin.Admin;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Running replays against a real broker: exactness, options, rate, cancel, one job per target, crash and resume. */
class ReplayExecutionTest extends ReplayTestBase {

    private static final Duration WAIT = Duration.ofSeconds(60);

    @Autowired
    ReplayWorker worker;

    private String approve(String id) {
        Response r = post(REPLAYS + "/" + id + "/approve", "{}");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return id;
    }

    @Test
    void writesExactlyThePlannedRecordsWithKeysHeadersAndTheThreeReplayHeaders() {
        String src = newTopic("ex-src", 1);
        String dst = newTopic("ex-dst", 1);
        KafkaFixture.produceNumbered(src, 50);
        String cluster = registerSandboxKafka();
        List<KafkaFixture.Got> original = KafkaFixture.readAll(src);

        // records 10..39 (30 of them), defaults: keys and headers kept, timestamps new
        String id = approve(planned(localOwner(), body(cluster, src, 10, 39, null, cluster, dst, null)));
        Instant before = Instant.now();
        JsonNode done = awaitStatus(id, WAIT, "succeeded", "failed");

        assertThat(done.get("status").asString()).as(done.toString()).isEqualTo("succeeded");
        assertThat(done.get("recordsDone").asLong()).isEqualTo(30);
        assertThat(done.get("lastSourceOffset").asLong()).isEqualTo(39);
        assertThat(done.get("error").isNull()).isTrue();
        List<KafkaFixture.Got> got = KafkaFixture.readAll(dst);
        assertThat(got).hasSize(30);
        for (int i = 0; i < 30; i++) {
            KafkaFixture.Got r = got.get(i);
            KafkaFixture.Got o = original.get(10 + i);
            assertThat(r.keyText()).isEqualTo(o.keyText());
            assertThat(r.valueText()).isEqualTo(o.valueText());
            assertThat(r.header("h")).isEqualTo(o.header("h"));
            assertThat(r.header("streamcore-replay-id")).isEqualTo(id);
            assertThat(r.header("streamcore-source")).isEqualTo(src + "/0/" + o.offset());
            assertThat(Instant.parse(r.header("streamcore-replayed-at"))).isBefore(before.plusSeconds(60));
            assertThat(r.timestamp()).isGreaterThanOrEqualTo(o.timestamp());
        }
        assertThat(actions(id)).containsExactly("replay.planned", "replay.approved", "replay.started", "replay.succeeded");
    }

    @Test
    void optionsDropKeysAndHeadersKeepTimestampsAndPickAPartition() throws Exception {
        String src = newTopic("ex-opt", 1);
        String dst = newTopic("ex-opt-dst", 3);
        KafkaFixture.produceNumbered(src, 20);
        Thread.sleep(30); // so a new timestamp would differ from the original
        String cluster = registerSandboxKafka();
        List<KafkaFixture.Got> original = KafkaFixture.readAll(src);

        String id = approve(planned(localOwner(), withTargetPartition(
                body(cluster, src, 0, 19, null, cluster, dst, opts("keepKeys", false, "keepHeaders", false,
                        "keepTimestamps", true)), 2)));
        awaitStatus(id, WAIT, "succeeded");

        List<KafkaFixture.Got> got = KafkaFixture.readAll(dst);
        assertThat(got).hasSize(20).allMatch(r -> r.partition() == 2);
        for (int i = 0; i < 20; i++) {
            KafkaFixture.Got r = got.get(i);
            assertThat(r.key()).isNull();
            assertThat(r.valueText()).isEqualTo(original.get(i).valueText());
            assertThat(r.headers().keySet()).containsExactlyInAnyOrder(
                    "streamcore-replay-id", "streamcore-source", "streamcore-replayed-at");
            assertThat(r.timestamp()).isEqualTo(original.get(i).timestamp());
        }
    }

    @Test
    void aFilteredReplayWritesOnlyTheMatchingRecords() {
        String src = newTopic("ex-flt", 1);
        String dst = newTopic("ex-flt-dst", 1);
        List<KafkaFixture.Rec> recs = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            recs.add(KafkaFixture.Rec.of("k" + i, i % 4 == 0 ? "keep-" + i : "skip-" + i));
        }
        KafkaFixture.produce(src, recs);
        String cluster = registerSandboxKafka();

        String id = approve(planned(localOwner(), body(cluster, src, 0, 39, "keep-", cluster, dst, null)));
        JsonNode done = awaitStatus(id, WAIT, "succeeded");

        assertThat(done.get("recordsDone").asLong()).isEqualTo(10);
        assertThat(KafkaFixture.readAll(dst)).hasSize(10).allMatch(r -> r.valueText().startsWith("keep-"));
    }

    @Test
    void theRateLimitIsRoughlyRespected() {
        String src = newTopic("ex-rate", 1);
        String dst = newTopic("ex-rate-dst", 1);
        KafkaFixture.produceNumbered(src, 150);
        String cluster = registerSandboxKafka();

        String id = planned(localOwner(), body(cluster, src, 0, 149, null, cluster, dst, opts("recordsPerSecond", 50)));
        long start = System.nanoTime();
        approve(id);
        awaitStatus(id, WAIT, "succeeded");
        double seconds = (System.nanoTime() - start) / 1e9;
        double rate = 150 / seconds;
        System.out.printf("MEASURED replay rate: 150 records in %.2f s = %.1f records/s (limit 50/s)%n", seconds, rate);

        // 150 records at 50/s need about 3 s; allow for the start-up and the small burst, and for slow machines
        assertThat(seconds).isGreaterThan(2.0).isLessThan(40.0);
        assertThat(rate).isLessThan(75.0);
        assertThat(KafkaFixture.readAll(dst)).hasSize(150);
    }

    @Test
    void cancelStopsAtTheNextRecordAndKeepsWhatWasWritten() throws Exception {
        String src = newTopic("ex-cancel", 1);
        String dst = newTopic("ex-cancel-dst", 1);
        KafkaFixture.produceNumbered(src, 400);
        String cluster = registerSandboxKafka();
        String id = approve(planned(localOwner(), body(cluster, src, 0, 399, null, cluster, dst, opts("recordsPerSecond", 40))));
        awaitStatus(id, WAIT, "running");
        waitFor(() -> KafkaFixture.endOffset(dst, 0) >= 20, Duration.ofSeconds(30));

        Response r = post(REPLAYS + "/" + id + "/cancel", null);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("status").asString()).isIn("running", "cancelled");
        JsonNode done = awaitStatus(id, Duration.ofSeconds(20), "cancelled");

        long written = KafkaFixture.endOffset(dst, 0);
        assertThat(written).isBetween(20L, 399L);
        assertThat(done.get("recordsDone").asLong()).isEqualTo(written);
        Thread.sleep(1500);
        assertThat(KafkaFixture.endOffset(dst, 0)).as("nothing is written after cancel").isEqualTo(written);
        assertThat(post(REPLAYS + "/" + id + "/cancel", null).status()).isEqualTo(409);
        assertThat(actions(id)).containsExactly("replay.planned", "replay.approved", "replay.started",
                "replay.cancel_requested", "replay.cancelled");
    }

    @Test
    void onlyOneJobRunsPerTargetClusterAndOthersWait() throws Exception {
        String src = newTopic("ex-one", 1);
        String dstA = newTopic("ex-one-a", 1);
        String dstB = newTopic("ex-one-b", 1);
        String dstC = newTopic("ex-one-c", 1);
        KafkaFixture.produceNumbered(src, 60);
        String clusterX = registerSandboxKafka();
        String clusterY = registerSandboxKafka();
        Map<String, Object> slow = opts("recordsPerSecond", 15);

        String a = planned(localOwner(), body(clusterX, src, 0, 59, null, clusterX, dstA, slow));
        String b = planned(localOwner(), body(clusterX, src, 0, 59, null, clusterX, dstB, slow));
        String c = planned(localOwner(), body(clusterY, src, 0, 59, null, clusterY, dstC, slow));
        approve(a);
        awaitStatus(a, WAIT, "running");
        approve(b);
        approve(c);
        awaitStatus(c, WAIT, "running"); // another target cluster runs at the same time as A

        for (int i = 0; i < 8; i++) {
            Thread.sleep(250);
            assertThat(job(b).get("status").asString()).as("B waits while A runs on the same target cluster")
                    .isEqualTo("approved");
            assertThat(job(a).get("status").asString()).isIn("running", "succeeded");
        }
        // an approved job that has not started can be cancelled directly
        Response cancelled = post(REPLAYS + "/" + b + "/cancel", null);
        assertThat(cancelled.status()).isEqualTo(200);
        assertThat(cancelled.json().get("status").asString()).isEqualTo("cancelled");
        assertThat(actions(b)).containsExactly("replay.planned", "replay.approved", "replay.cancelled");

        // a fourth job on cluster X starts only after A has finished
        String d = planned(localOwner(), body(clusterX, src, 0, 9, null, clusterX, dstB, null));
        approve(d);
        awaitStatus(a, WAIT, "succeeded");
        awaitStatus(c, WAIT, "succeeded");
        awaitStatus(d, WAIT, "succeeded");
        long aDone = auditId(a, "replay.succeeded");
        long dStart = auditId(d, "replay.started");
        assertThat(dStart).as("D started after A succeeded").isGreaterThan(aDone);
        assertThat(KafkaFixture.readAll(dstA)).hasSize(60);
        assertThat(KafkaFixture.readAll(dstC)).hasSize(60);
        assertThat(KafkaFixture.readAll(dstB)).hasSize(10);
    }

    @Test
    void aWorkerThatDiesMidRunIsReplacedAndTheJobResumesFromItsLastCheckpoint() throws Exception {
        String src = newTopic("ex-crash", 1);
        String dst = newTopic("ex-crash-dst", 1);
        int planned = 1500;
        KafkaFixture.produceNumbered(src, planned);
        String cluster = registerSandboxKafka();
        String id = approve(planned(localOwner(), body(cluster, src, 0, planned - 1, null, cluster, dst,
                opts("recordsPerSecond", 400))));
        UUID jobId = UUID.fromString(id);
        try {
            waitFor(() -> recordsDone(jobId) >= 400, Duration.ofSeconds(30));
            worker.halt(); // the process "dies": no status, no lease release, in-flight records dropped

            long checkpoint = recordsDone(jobId);
            Long checkpointOffset = ownerTx(workspaceId("local"), j -> j.sql(
                    "select last_source_offset from replay_jobs where id = :id").param("id", jobId)
                    .query((rs, i) -> rs.getObject(1, Long.class)).single());
            assertThat(job(id).get("status").asString()).isEqualTo("running");
            assertThat(checkpoint).isBetween(400L, (long) planned - 1);
            assertThat(checkpointOffset).isEqualTo(checkpoint - 1);

            // let the lease run out (4 s in tests); nothing moves meanwhile
            Thread.sleep(4500);
            long firstRun = KafkaFixture.endOffset(dst, 0);
            assertThat(firstRun - checkpoint).as("records written after the last checkpoint")
                    .isBetween(0L, 200L); // checkpoint-records is 200 in tests
            assertThat(recordsDone(jobId)).as("a dead worker does not move the job").isEqualTo(checkpoint);
            assertThat(job(id).get("status").asString()).isEqualTo("running");
            worker.start();
            JsonNode done = awaitStatus(id, WAIT, "succeeded", "failed");

            assertThat(done.get("status").asString()).as(done.toString()).isEqualTo("succeeded");
            assertThat(done.get("recordsDone").asLong()).isEqualTo(planned);
            List<KafkaFixture.Got> got = KafkaFixture.readAll(dst);
            // at-least-once: exactly the records after the last checkpoint were written twice
            assertThat((long) got.size()).isEqualTo(planned + (firstRun - checkpoint));
            Set<String> sources = new HashSet<>();
            for (KafkaFixture.Got r : got) {
                assertThat(r.header("streamcore-replay-id")).isEqualTo(id);
                assertThat(r.header("streamcore-replayed-at")).isNotNull();
                sources.add(r.header("streamcore-source"));
            }
            Set<String> expected = new HashSet<>();
            for (int i = 0; i < planned; i++) {
                expected.add(src + "/0/" + i);
            }
            assertThat(sources).as("de-duplicating by streamcore-source gives exactly the planned set").isEqualTo(expected);
            assertThat(actions(id)).containsExactly("replay.planned", "replay.approved", "replay.started",
                    "replay.resumed", "replay.succeeded");
        } finally {
            if (!worker.isRunning()) {
                worker.start();
            }
        }
    }

    @Test
    void aFailureIsRecordedAndTheTargetTopicIsNeverCreated() throws Exception {
        String src = newTopic("ex-fail", 1);
        String dst = newTopic("ex-fail-dst", 1);
        KafkaFixture.produceNumbered(src, 10);
        String cluster = registerSandboxKafka();
        String id = planned(localOwner(), body(cluster, src, 0, 9, null, cluster, dst, null));
        worker.halt();
        try {
            approve(id);
            try (Admin admin = KafkaFixture.admin()) {
                admin.deleteTopics(List.of(dst)).all().get();
            }
        } finally {
            worker.start();
        }

        JsonNode done = awaitStatus(id, WAIT, "failed");

        assertThat(done.get("error").asString()).contains("target topic");
        assertThat(done.get("recordsDone").asLong()).isZero();
        assertThat(KafkaFixture.topicNames()).doesNotContain(dst);
        assertThat(actions(id)).containsExactly("replay.planned", "replay.approved", "replay.started", "replay.failed");
    }

    @Test
    void aTargetThatStoppedBeingASandboxAfterApprovalFailsTheJobWithoutWriting() throws Exception {
        assertTargetChangeFailsTheJob("update clusters set is_sandbox = false where id = :c");
    }

    @Test
    void aTargetWhoseBootstrapServersChangedAfterApprovalFailsTheJobWithoutWriting() throws Exception {
        assertTargetChangeFailsTheJob("update clusters set bootstrap_servers = 'elsewhere.invalid:9092' where id = :c");
    }

    private void assertTargetChangeFailsTheJob(String changeSql) throws Exception {
        String src = newTopic("ex-chg", 1);
        String dst = newTopic("ex-chg-dst", 1);
        KafkaFixture.produceNumbered(src, 10);
        String cluster = registerSandboxKafka();
        String id = planned(localOwner(), body(cluster, src, 0, 9, null, cluster, dst, null));
        worker.halt();
        try {
            approve(id);
            ownerTx(workspaceId("local"), j -> j.sql(changeSql).param("c", UUID.fromString(cluster)).update());
        } finally {
            worker.start();
        }

        JsonNode done = awaitStatus(id, WAIT, "succeeded", "failed");

        assertThat(done.get("status").asString()).as(done.toString()).isEqualTo("failed");
        assertThat(done.get("error").asString()).contains("changed after approval");
        assertThat(done.get("recordsDone").asLong()).isZero();
        assertThat(KafkaFixture.readAll(dst)).isEmpty();
    }

    private static long recordsDone(UUID id) {
        return ownerTx(workspaceId("local"), j -> j.sql("select records_done from replay_jobs where id = :id")
                .param("id", id).query(Long.class).single());
    }

    private static long auditId(String jobId, String action) {
        return ownerTx(workspaceId("local"), j -> j.sql("select id from audit_events where target = :t and action = :a")
                .param("t", jobId).param("a", action).query(Long.class).single());
    }

    private static void waitFor(java.util.function.BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("condition not met within " + timeout);
    }
}
