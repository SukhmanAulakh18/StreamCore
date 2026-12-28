package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabService;
import io.github.sukhmanaulakh18.streamcore.lab.ExperimentCatalog;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import io.github.sukhmanaulakh18.streamcore.lab.RunIds;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Every lab operation through the API, against the shared Kafka container as a sandbox cluster (ADR-0020). */
class LabApiTest extends IntegrationTestBase {
    private static final String LAB = "/api/v1/workspaces/local/lab";

    @Autowired
    LabService labs;

    private static String start(String experiment, String cluster, Map<String, Object> config, List<String> bugs) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("experiment", experiment);
        body.put("clusterId", cluster);
        body.put("config", config);
        body.put("sampleBugs", bugs);
        return JSON.writeValueAsString(body);
    }

    /** A small duplicate run: seconds, not the 120 s default ceiling. */
    private static final Map<String, Object> SMALL = Map.of("events", 90, "ratePerSecond", 300, "partitions", 2, "keys", 6,
            "baselineEvents", 30);

    private JsonNode await(String id) {
        long deadline = System.nanoTime() + Duration.ofSeconds(150).toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            Response r = get(LAB + "/runs/" + id);
            assertThat(r.status()).as(r.body()).isEqualTo(200);
            last = r.json();
            if (!"running".equals(last.get("status").asString())) {
                return last;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("run " + id + " still running; last: " + last);
    }

    private static List<String> actions(String runId) {
        return ownerTx(workspaceId("local"), j -> j.sql("select action from audit_events where target = :t order by id")
                .param("t", runId).query(String.class).list());
    }

    private static boolean passed(JsonNode run, String invariant) {
        for (JsonNode i : run.get("report").get("invariants")) {
            if (i.get("invariant").asString().equals(invariant)) {
                return i.get("passed").asBoolean();
            }
        }
        throw new AssertionError("no invariant " + invariant + " in " + run.get("report"));
    }

    /** Waits until no run is active in the local workspace, so tests can follow each other. */
    private void idle() {
        for (JsonNode run : get(LAB + "/runs?limit=5").json().get("items")) {
            if ("running".equals(run.get("status").asString())) {
                await(run.get("id").asString());
            }
        }
    }

    @Test
    void theCatalogueIsTheLibrarysCatalogue() {
        Response r = get(LAB + "/experiments");
        assertThat(r.status()).isEqualTo(200);
        List<String> ids = new ArrayList<>();
        r.json().get("items").forEach(e -> ids.add(e.get("id").asString()));
        assertThat(ids).containsExactlyElementsOf(ExperimentCatalog.experiments().stream().map(e -> e.id()).toList());
        assertThat(ids).hasSize(9);
        assertThat(r.json().get("sampleBugs")).hasSize(7);
        JsonNode duplicate = r.json().get("items").get(0);
        assertThat(duplicate.get("catches").get(0).asString()).isEqualTo("not_idempotent");
        assertThat(duplicate.get("limits").get("duplicateRatio").asDouble()).isEqualTo(1.0);
        // This application has no Toxiproxy: only dependency_failure says it cannot run, and why.
        assertThat(r.json().get("unavailable").propertyNames()).containsExactly("dependency_failure");
        assertThat(r.json().get("unavailable").get("dependency_failure").asString()).contains("toxiproxy");
    }

    @Test
    void aSeededBugFailsTheMappedInvariantAndALaterCleanRunPasses() {
        idle();
        String cluster = registerSandboxKafka();
        Response started = post(LAB + "/runs", start("duplicate", cluster, SMALL, List.of("not_idempotent")));
        assertThat(started.status()).as(started.body()).isEqualTo(202);
        assertThat(started.header("Location")).startsWith(LAB + "/runs/");
        assertThat(started.json().get("status").asString()).isEqualTo("running");
        assertThat(started.json().get("report").isNull()).isTrue();
        assertThat(started.json().get("sampleBugs").get(0).asString()).isEqualTo("not_idempotent");
        String id = started.json().get("id").asString();

        JsonNode run = await(id);
        assertThat(run.get("status").asString()).as(run.toString()).isEqualTo("failed");
        assertThat(passed(run, "no_duplicates")).isFalse();
        assertThat(run.get("report").get("cleanup").asString()).isEqualTo("done");
        assertThat(run.get("finishedAt").isNull()).isFalse();
        assertThat(run.get("startedBy").get("email").asString()).isEqualTo(localOwner().email);
        assertThat(actions(id)).containsExactly("lab.run_started", "lab.run_finished");
        String details = ownerTx(workspaceId("local"), j -> j.sql(
                "select details::text from audit_events where target = :t and action = 'lab.run_finished'")
                .param("t", id).query(String.class).single());
        assertThat(details).contains("failed");

        // The list has no reports; the effects table was dropped.
        JsonNode listed = get(LAB + "/runs?limit=1").json().get("items").get(0);
        assertThat(listed.get("id").asString()).isEqualTo(id);
        assertThat(listed.get("report").isNull()).isTrue();
        long leftovers = ownerTx(null, j -> j.sql(
                "select count(*) from information_schema.tables where table_schema = 'lab_effects'")
                .query(Long.class).single());
        assertThat(leftovers).isZero();

        String clean = post(LAB + "/runs", start("duplicate", cluster, SMALL, List.of())).json().get("id").asString();
        JsonNode passedRun = await(clean);
        assertThat(passedRun.get("status").asString()).as(passedRun.toString()).isEqualTo("passed");
        assertThat(passed(passedRun, "no_duplicates")).isTrue();
    }

    @Test
    void aNonSandboxClusterAndTooLargeAConfigAreUnprocessable() {
        idle();
        Response notSandbox = post(LAB + "/runs", start("duplicate", registerKafka(), Map.of(), List.of()));
        assertThat(notSandbox.status()).isEqualTo(422);
        assertThat(notSandbox.json().get("detail").asString()).contains("sandbox");

        String sandbox = registerSandboxKafka();
        Response tooBig = post(LAB + "/runs", start("duplicate", sandbox, Map.of("duplicateRatio", 5), List.of()));
        assertThat(tooBig.status()).as(tooBig.body()).isEqualTo(422);
        assertThat(tooBig.json().get("detail").asString()).contains("duplicateRatio");
        assertThat(post(LAB + "/runs", start("duplicate", sandbox, Map.of("nope", 1), List.of())).status()).isEqualTo(422);

        Response noToxiproxy = post(LAB + "/runs", start("dependency_failure", sandbox, Map.of(), List.of()));
        assertThat(noToxiproxy.status()).as(noToxiproxy.body()).isEqualTo(422);
        assertThat(noToxiproxy.json().get("detail").asString()).contains("Toxiproxy");

        assertThat(post(LAB + "/runs", start("nope", sandbox, Map.of(), List.of())).status()).isEqualTo(400);
        assertThat(post(LAB + "/runs", start("duplicate", sandbox, Map.of(), List.of("nope"))).status()).isEqualTo(400);
        assertThat(post(LAB + "/runs", start("duplicate", UUID.randomUUID().toString(), Map.of(), List.of())).status())
                .isEqualTo(404);
        assertThat(get(LAB + "/runs").json().get("items").size()).isNotNegative();
    }

    @Test
    void aSecondRunIsRefusedAndCancelStopsTheFirstAndIsAudited() {
        idle();
        String cluster = registerSandboxKafka();
        String id = post(LAB + "/runs", start("duplicate", cluster, SMALL, List.of())).json().get("id").asString();
        Response second = post(LAB + "/runs", start("duplicate", cluster, SMALL, List.of()));
        assertThat(second.status()).as(second.body()).isEqualTo(409);

        Response cancel = post(LAB + "/runs/" + id + "/cancel", "{}");
        assertThat(cancel.status()).as(cancel.body()).isEqualTo(200);
        JsonNode run = await(id);
        assertThat(run.get("status").asString()).as(run.toString()).isIn("cancelled", "passed", "failed");
        assertThat(actions(id)).contains("lab.run_started", "lab.run_cancelled", "lab.run_finished");
        assertThat(post(LAB + "/runs/" + id + "/cancel", "{}").status()).isEqualTo(409);
        assertThat(post(LAB + "/runs/" + UUID.randomUUID() + "/cancel", "{}").status()).isEqualTo(404);
        assertThat(get(LAB + "/runs/not-a-uuid").status()).isEqualTo(404);
    }

    @Test
    void aRunLeftRunningByAPreviousProcessIsClosedAtStartup() {
        idle();
        UUID ws = workspaceId("local");
        UUID id = UUID.randomUUID();
        UUID cluster = UUID.fromString(registerSandboxKafka());
        ownerTx(ws, j -> j.sql("""
                insert into lab_runs (id, workspace_id, experiment, cluster_id, request, status, requested_by, started_at)
                values (:id, :ws, 'duplicate', :cluster, cast(:req as jsonb), 'running',
                        (select id from users where email = :email), now())
                """)
                .param("id", id).param("ws", ws).param("cluster", cluster)
                .param("req", "{\"experiment\":\"duplicate\",\"clusterId\":\"" + cluster + "\",\"config\":{},\"sampleBugs\":[]}")
                .param("email", localOwner().email).update());
        assertThat(get(LAB + "/runs/" + id).json().get("status").asString()).isEqualTo("running");

        // The 30-second sweep may close it first, so check the outcome, not which call closed it.
        labs.recoverInterruptedRuns();

        JsonNode run = get(LAB + "/runs/" + id).json();
        assertThat(run.get("status").asString()).isEqualTo("error");
        assertThat(run.get("error").asString()).isEqualTo("control plane restarted");
        assertThat(run.get("finishedAt").isNull()).isFalse();
        assertThat(actions(id.toString())).containsExactly("lab.run_finished");
        assertThat(labs.recoverInterruptedRuns()).isZero();
    }

    private void insertRunning(UUID id, UUID cluster, String startedAt, String owner, String heartbeat) {
        UUID ws = workspaceId("local");
        ownerTx(ws, j -> j.sql("""
                insert into lab_runs (id, workspace_id, experiment, cluster_id, request, status, requested_by, started_at,
                                      owner, heartbeat_at)
                values (:id, :ws, 'duplicate', :cluster, cast(:req as jsonb), 'running',
                        (select id from users where email = :email), now() - cast(:started as interval),
                        :owner, case when cast(:hb as text) is null then null else now() - cast(:hb as interval) end)
                """)
                .param("id", id).param("ws", ws).param("cluster", cluster)
                .param("req", "{\"experiment\":\"duplicate\",\"clusterId\":\"" + cluster + "\",\"config\":{},\"sampleBugs\":[]}")
                .param("email", localOwner().email).param("started", startedAt).param("owner", owner)
                .param("hb", heartbeat, java.sql.Types.VARCHAR).update());
    }

    @Test
    void aRunPastItsDeadlineDoesNotBlockANewRun() {
        idle();
        UUID cluster = UUID.fromString(registerSandboxKafka());
        UUID old = UUID.randomUUID();
        // started an hour ago (default maximum 120 s plus grace is long past), its owner even claims to be alive
        insertRunning(old, cluster, "1 hour", "some-other-instance", "0 seconds");

        Response started = post(LAB + "/runs", start("duplicate", cluster.toString(), SMALL, List.of()));

        assertThat(started.status()).as(started.body()).isEqualTo(202);
        JsonNode closed = get(LAB + "/runs/" + old).json();
        assertThat(closed.get("status").asString()).isEqualTo("error");
        assertThat(closed.get("error").asString()).contains("maximum duration");
        await(started.json().get("id").asString());
    }

    @Test
    void recoveryAndCancelLeaveRunsOfLiveInstancesAlone() {
        idle();
        UUID cluster = UUID.fromString(registerSandboxKafka());
        UUID id = UUID.randomUUID();
        insertRunning(id, cluster, "10 seconds", "some-other-instance", "5 seconds");

        assertThat(labs.recoverInterruptedRuns()).isZero();
        assertThat(get(LAB + "/runs/" + id).json().get("status").asString()).isEqualTo("running");

        // cancel only records the request; the owner stops the run at its next heartbeat
        assertThat(post(LAB + "/runs/" + id + "/cancel", "{}").status()).isEqualTo(200);
        assertThat(get(LAB + "/runs/" + id).json().get("status").asString()).isEqualTo("running");
        Boolean cancelRequested = ownerTx(workspaceId("local"), j -> j.sql("select cancel_requested from lab_runs where id = :id")
                .param("id", id).query(Boolean.class).single());
        assertThat(cancelRequested).isTrue();

        // once its heartbeat is stale the owner is gone and recovery closes it
        ownerTx(workspaceId("local"), j -> j.sql("update lab_runs set heartbeat_at = now() - interval '5 minutes' where id = :id")
                .param("id", id).update());
        // The 30-second sweep may close it first, so check the outcome, not which call closed it.
        labs.recoverInterruptedRuns();
        assertThat(get(LAB + "/runs/" + id).json().get("status").asString()).isEqualTo("error");
    }

    @Test
    void runsAreInvisibleToOtherWorkspacesAndRolesAreEnforced() {
        idle();
        String cluster = registerSandboxKafka();
        String id = post(LAB + "/runs", start("duplicate", cluster, SMALL, List.of())).json().get("id").asString();

        Tenant other = newTenant();
        String otherLab = "/api/v1/workspaces/" + other.slug() + "/lab";
        assertThat(other.owner().get(otherLab + "/runs/" + id).status()).isEqualTo(404);
        assertThat(other.owner().post(otherLab + "/runs/" + id + "/cancel", "{}").status()).isEqualTo(404);
        assertThat(other.owner().get(otherLab + "/runs").json().get("items")).isEmpty();
        // Not a member of the local workspace: the whole workspace is 404.
        assertThat(other.owner().get(LAB + "/runs/" + id).status()).isEqualTo(404);

        Client viewer = userIn("local", "viewer");
        assertThat(viewer.get(LAB + "/runs/" + id).status()).isEqualTo(200);
        assertThat(viewer.get(LAB + "/experiments").status()).isEqualTo(200);
        assertThat(viewer.post(LAB + "/runs", start("duplicate", cluster, SMALL, List.of())).status()).isEqualTo(403);
        assertThat(viewer.post(LAB + "/runs/" + id + "/cancel", "{}").status()).isEqualTo(403);

        post(LAB + "/runs/" + id + "/cancel", "{}");
        await(id);
    }

    @Autowired
    org.springframework.core.env.Environment env;

    @Test
    void recoveryRemovesOnlyTheInterruptedRunsOwnResources() throws Exception {
        idle();
        UUID cluster = UUID.fromString(registerSandboxKafka());
        Tenant other = newTenant();
        Response registered = other.owner().post("/api/v1/workspaces/" + other.slug() + "/clusters", JSON.writeValueAsString(
                Map.of("name", "other", "bootstrapServers", kafkaBootstrap(), "isSandbox", true)));
        assertThat(registered.status()).as(registered.body()).isEqualTo(201);

        UUID interrupted = RunIds.newRunId();
        UUID live = RunIds.newRunId(); // running in another instance, on another workspace's cluster
        UUID restarted = RunIds.newRunId(); // started on the same cluster after the restart
        insertRunning(interrupted, cluster, "5 minutes", "a-dead-instance", "5 minutes");
        ownerTx(workspaceId(other.slug()), j -> j.sql("""
                insert into lab_runs (id, workspace_id, experiment, cluster_id, request, status, started_at, owner, heartbeat_at,
                                      requested_by)
                select :id, :ws, 'duplicate', :cluster, cast('{}' as jsonb), 'running', now(), 'another-instance',
                       now() + interval '1 hour', id from users where email = :email
                """)
                .param("id", live).param("ws", workspaceId(other.slug()))
                .param("cluster", UUID.fromString(registered.json().get("id").asString()))
                .param("email", other.owner().email).update());

        try (Admin admin = Admin.create(Map.<String, Object>of("bootstrap.servers", kafkaBootstrap()));
                Connection db = DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url")
                        + "&currentSchema=lab_effects", env.getRequiredProperty("spring.datasource.username"),
                        env.getRequiredProperty("spring.datasource.password"));
                Statement st = db.createStatement()) {
            for (UUID id : List.of(interrupted, live, restarted)) {
                admin.createTopics(List.of(new NewTopic(RunIds.ordersTopic(id), 1, (short) 1),
                        new NewTopic(RunIds.dlqTopic(id), 1, (short) 1))).all().get(30, TimeUnit.SECONDS);
                st.execute("create table " + RunIds.effectsTable(id) + " (id int)");
            }

            // The 30-second sweep may close it first, so check the outcome, not which call closed it.
            labs.recoverInterruptedRuns();
            assertThat(get(LAB + "/runs/" + interrupted).json().get("status").asString()).isEqualTo("error");
            assertThat(other.owner().get("/api/v1/workspaces/" + other.slug() + "/lab/runs/" + live).json()
                    .get("status").asString()).isEqualTo("running");

            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (tables(st).contains(RunIds.effectsTable(interrupted))) {
                assertThat(System.nanoTime()).as("cleanup ran").isLessThan(deadline);
                Thread.sleep(200);
            }
            Thread.sleep(1000);
            assertThat(tables(st)).contains(RunIds.effectsTable(live), RunIds.effectsTable(restarted));
            assertThat(admin.listTopics().names().get(30, TimeUnit.SECONDS))
                    .contains(RunIds.ordersTopic(live), RunIds.dlqTopic(live), RunIds.ordersTopic(restarted),
                            RunIds.dlqTopic(restarted))
                    .doesNotContain(RunIds.ordersTopic(interrupted), RunIds.dlqTopic(interrupted));
        } finally {
            ownerTx(workspaceId(other.slug()), j -> j.sql("update lab_runs set status = 'error', finished_at = now()"
                    + " where id = :id").param("id", live).update());
        }
    }

    private static List<String> tables(Statement st) throws Exception {
        List<String> names = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("select table_name from information_schema.tables"
                + " where table_schema = 'lab_effects'")) {
            while (rs.next()) {
                names.add(rs.getString(1));
            }
        }
        return names;
    }

    @Test
    void aRunClosedByAnotherInstanceStopsProducing() throws Exception {
        idle();
        String cluster = registerSandboxKafka();
        Response started = post(LAB + "/runs", start("duplicate", cluster,
                Map.of("events", 6000, "ratePerSecond", 100, "partitions", 2, "keys", 6), List.of()));
        assertThat(started.status()).as(started.body()).isEqualTo(202);
        UUID id = UUID.fromString(started.json().get("id").asString());
        String orders = RunIds.ordersTopic(id);
        try (Admin admin = Admin.create(Map.<String, Object>of("bootstrap.servers", kafkaBootstrap()))) {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (records(admin, orders) == 0) {
                assertThat(System.nanoTime()).as("the run is producing").isLessThan(deadline);
                Thread.sleep(200);
            }

            ownerTx(workspaceId("local"), j -> j.sql("update lab_runs set status = 'error', error = 'closed elsewhere',"
                    + " finished_at = now() where id = :id").param("id", id).update());

            // one heartbeat (10 s) to notice, then the run stops and removes its own topics; left alone it takes a minute
            deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (admin.listTopics().names().get(30, TimeUnit.SECONDS).contains(orders)) {
                assertThat(System.nanoTime()).as("the run stopped").isLessThan(deadline);
                Thread.sleep(200);
            }
        }
        JsonNode run = get(LAB + "/runs/" + id).json();
        assertThat(run.get("status").asString()).isEqualTo("error");
        assertThat(run.get("error").asString()).isEqualTo("closed elsewhere");
    }

    private static long records(Admin admin, String topic) throws Exception {
        if (!admin.listTopics().names().get(30, TimeUnit.SECONDS).contains(topic)) {
            return 0;
        }
        Map<TopicPartition, OffsetSpec> latest = new LinkedHashMap<>();
        for (int p = 0; p < 2; p++) {
            latest.put(new TopicPartition(topic, p), OffsetSpec.latest());
        }
        try {
            return admin.listOffsets(latest).all().get(30, TimeUnit.SECONDS).values().stream()
                    .mapToLong(o -> o.offset()).sum();
        } catch (java.util.concurrent.ExecutionException notYetThere) {
            return 0;
        }
    }
}
