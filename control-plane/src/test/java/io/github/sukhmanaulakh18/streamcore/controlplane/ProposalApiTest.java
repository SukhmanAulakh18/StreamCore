package io.github.sukhmanaulakh18.streamcore.controlplane;

import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi.answer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties.Diagnostics.Model;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.DiagnosisModel;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.DiagnosisModelConfig;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.FakeMessagesApi;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import tools.jackson.databind.JsonNode;

/** A model's proposed replay, from the report to the approved job (ADR-0028), against a fake Messages API. */
@DirtiesContext
class ProposalApiTest extends ReplayTestBase {

    @org.springframework.beans.factory.annotation.Autowired
    private io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticsRetention retention;

    private static final FakeMessagesApi API = new FakeMessagesApi();
    private static final String SETTINGS = "/api/v1/workspaces/local/settings";
    private static final String REPORTS = "/api/v1/workspaces/local/diagnostics/reports/";

    @TestConfiguration(proxyBeanMethods = false)
    static class FakeModel {
        @Bean
        @Primary
        DiagnosisModel fakeApiModel() {
            return DiagnosisModelConfig.create(new Model(Model.Provider.ANTHROPIC, "claude-opus-5-6", "medium", 2,
                    16000, Duration.ofSeconds(20), true, API.url(), 0), name -> FakeMessagesApi.KEY);
        }
    }

    private String source;
    private String target;

    @BeforeEach
    void topics() {
        API.reset();
        target = newTopic("prop", 1);
        source = target + ".dlq";
        KafkaFixture.createTopic(source, 1);
        KafkaFixture.produceNumbered(source, 6);
        API.always(answer(Map.of("summary", "s", "hypotheses", List.of(), "proposal", Map.of("kind", "replay",
                "sourceTopic", source, "targetTopic", target, "reason", "The failures have stopped."))));
        settings(Map.of("modelProposals", true));
    }

    @AfterEach
    void defaults() {
        settings(Map.of("modelProposals", false, "requireSecondApprover", false, "payloadMinRole", "viewer"));
    }

    private void settings(Map<String, Object> body) {
        Response r = patch(SETTINGS, JSON.writeValueAsString(body));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
    }

    private JsonNode report(String cluster) {
        String diagnostics = clusterPath(cluster) + "/diagnostics";
        Response started = post(diagnostics, null);
        assertThat(started.status()).as(started.body()).isEqualTo(202);
        String path = diagnostics + "/" + started.json().get("id").asString();
        Instant deadline = Instant.now().plusSeconds(60);
        while (true) {
            JsonNode report = get(path).json();
            if (!"RUNNING".equals(report.get("status").asString())) {
                assertThat(report.get("model").get("used").asBoolean()).as(report.get("model").toString()).isTrue();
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

    private JsonNode reread(String cluster, String report) {
        return get(clusterPath(cluster) + "/diagnostics/" + report).json().get("model");
    }

    private static Response planProposal(Client client, String report) {
        return client.post(REPORTS + report + "/proposal/plan", null);
    }

    private static List<String> proposalActions(String report) {
        return ownerTx(workspaceId("local"), j -> j.sql("select action from audit_events where target = :t"
                        + " and action like 'diagnosis.%' order by id")
                .param("t", report).query(String.class).list());
    }

    private long jobsFrom(String report) {
        return ownerTx(workspaceId("local"), j -> j.sql("select count(*) from replay_jobs where proposal_report_id"
                + " = cast(:r as uuid)").param("r", report).query(Long.class).single());
    }

    @Test
    void noProposalIsStoredUnlessTheWorkspaceEnablesThem() {
        settings(Map.of("modelProposals", false));
        String cluster = registerSandboxKafka();

        JsonNode report = report(cluster);

        assertThat(report.get("model").get("proposal").isNull()).isTrue();
        assertThat(report.get("model").get("proposalDropped").asString()).isEqualTo("disabled");
        assertThat(planProposal(localOwner(), report.get("id").asString()).status()).isEqualTo(404);
    }

    @Test
    void anOperatorPlansItAsAnOrdinaryReplayOnce() {
        String cluster = registerSandboxKafka();
        JsonNode report = report(cluster);
        String id = report.get("id").asString();
        assertThat(report.get("model").get("proposal").get("status").asString()).isEqualTo("open");
        Client operator = userIn("local", "operator");

        Response r = planProposal(operator, id);

        assertThat(r.status()).as(r.body()).isEqualTo(201);
        JsonNode job = r.json();
        String jobId = job.get("id").asString();
        assertThat(r.header("Location")).endsWith("/replays/" + jobId);
        assertThat(job.get("status").asString()).isEqualTo("planned");
        assertThat(job.get("proposedByModel").asBoolean()).isTrue();
        assertThat(job.get("proposalReportId").asString()).isEqualTo(id);
        assertThat(job.get("requestedBy").get("email").asString()).isEqualTo(operator.email);
        assertThat(job.get("source").get("topic").asString()).isEqualTo(source);
        assertThat(job.get("source").get("fromOffset").asLong()).isZero();
        assertThat(job.get("source").get("toOffset").asLong()).isEqualTo(5);
        assertThat(job.get("target").get("topic").asString()).isEqualTo(target);
        assertThat(job.get("plan").get("records").asLong()).isEqualTo(6);
        assertThat(job(jobId).get("proposedByModel").asBoolean()).isTrue();
        assertThat(KafkaFixture.endOffset(target, 0)).isZero();
        JsonNode proposal = reread(cluster, id).get("proposal");
        assertThat(proposal.get("status").asString()).isEqualTo("planned");
        assertThat(proposal.get("replayId").asString()).isEqualTo(jobId);
        assertThat(proposalActions(id)).containsExactly("diagnosis.proposal_planned");
        assertThat(actions(jobId)).containsExactly("replay.planned");
        String labelled = ownerTx(workspaceId("local"), j -> j.sql("select details ->> 'proposedByModel' from audit_events"
                + " where target = :t").param("t", jobId).query(String.class).single());
        assertThat(labelled).isEqualTo("true");

        assertThat(planProposal(operator, id).status()).isEqualTo(409);
        assertThat(operator.post(REPORTS + id + "/proposal/dismiss", null).status()).isEqualTo(409);
        assertThat(jobsFrom(id)).isEqualTo(1);
    }

    @Test
    void retentionKeepsAReportAReplayWasPlannedFrom() {
        String cluster = registerSandboxKafka();
        String linked = report(cluster).get("id").asString();
        String unused = report(cluster).get("id").asString();
        assertThat(planProposal(userIn("local", "operator"), linked).status()).isEqualTo(201);
        ownerTx(workspaceId("local"), j -> j.sql("update diagnostic_reports set started_at = started_at - interval '90 days'"
                + " where id in (:a, :b)").param("a", UUID.fromString(linked)).param("b", UUID.fromString(unused)).update());

        retention.purge();

        assertThat(reread(cluster, linked).get("proposal").get("status").asString()).isEqualTo("planned");
        assertThat(get(clusterPath(cluster) + "/diagnostics/" + unused).status()).isEqualTo(404);
    }

    @Test
    void twoRequestsAtOnceMakeOneReplay() {
        String id = report(registerSandboxKafka()).get("id").asString();
        Client first = userIn("local", "operator");
        Client second = userIn("local", "operator");

        var a = CompletableFuture.supplyAsync(() -> planProposal(first, id).status());
        var b = CompletableFuture.supplyAsync(() -> planProposal(second, id).status());

        assertThat(List.of(a.join(), b.join())).containsExactlyInAnyOrder(201, 409);
        assertThat(jobsFrom(id)).isEqualTo(1);
    }

    @Test
    void onlyAnOperatorsSessionCanPlanOrDismiss() {
        String cluster = registerSandboxKafka();
        String id = report(cluster).get("id").asString();
        Client owner = localOwner();
        Response token = owner.post("/api/v1/workspaces/local/tokens",
                JSON.writeValueAsString(Map.of("name", "assistant", "role", "admin")));
        assertThat(token.status()).as(token.body()).isEqualTo(201);
        Client byToken = newClient().bearer(token.json().get("token").asString());
        Client byKey = newClient().bearer(apiKey(owner, "local", "admin"));

        for (Client refused : List.of(userIn("local", "viewer"), byToken, byKey)) {
            assertThat(planProposal(refused, id).status()).isEqualTo(403);
            assertThat(refused.post(REPORTS + id + "/proposal/dismiss", null).status()).isEqualTo(403);
        }

        assertThat(jobsFrom(id)).isZero();
        assertThat(reread(cluster, id).get("proposal").get("status").asString()).isEqualTo("open");

        // MCP shows the proposal and offers no way to act on it.
        Response mcp = byToken.send("POST", "/mcp", McpTest.body("tools/call",
                        Map.of("name", "get_latest_diagnosis", "arguments", Map.of("cluster", cluster))),
                McpTest.headers("tools/call", "get_latest_diagnosis"));
        assertThat(mcp.status()).as(mcp.body()).isEqualTo(200);
        assertThat(mcp.json().get("result").get("structuredContent").get("report").get("model").get("proposal")
                .get("sourceTopic").asString()).isEqualTo(source);
    }

    @Test
    void aDismissedProposalCannotBePlanned() {
        String cluster = registerSandboxKafka();
        String id = report(cluster).get("id").asString();
        Client operator = userIn("local", "operator");

        assertThat(operator.post(REPORTS + id + "/proposal/dismiss", null).status()).isEqualTo(204);

        assertThat(reread(cluster, id).get("proposal").get("status").asString()).isEqualTo("dismissed");
        assertThat(planProposal(operator, id).status()).isEqualTo(409);
        assertThat(operator.post(REPORTS + id + "/proposal/dismiss", null).status()).isEqualTo(409);
        assertThat(jobsFrom(id)).isZero();
        assertThat(proposalActions(id)).containsExactly("diagnosis.proposal_dismissed");
    }

    @Test
    void intoProductionItNeedsTheSecondApproverSettingAndAnotherAdmin() {
        String cluster = registerKafka();
        assertThat(report(cluster).get("model").get("proposalDropped").asString()).isEqualTo("needs_second_approver");

        settings(Map.of("requireSecondApprover", true));
        String id = report(cluster).get("id").asString();
        Client planner = userIn("local", "admin");

        // Turned off after the report: the proposal is there, but planning it is refused.
        settings(Map.of("requireSecondApprover", false));
        assertThat(planProposal(planner, id).status()).isEqualTo(409);
        assertThat(jobsFrom(id)).isZero();
        settings(Map.of("requireSecondApprover", true));

        Response r = planProposal(planner, id);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        String approve = REPLAYS + "/" + r.json().get("id").asString() + "/approve";
        String confirm = JSON.writeValueAsString(Map.of("confirmTopic", target));
        Response own = planner.post(approve, confirm);
        assertThat(own.status()).as(own.body()).isEqualTo(403);
        assertThat(own.body()).contains("second admin");
        Response other = userIn("local", "admin").post(approve, confirm);
        assertThat(other.status()).as(other.body()).isEqualTo(200);
    }

    @Test
    void turningProposalsOffStopsAnOpenOne() {
        String id = report(registerSandboxKafka()).get("id").asString();
        settings(Map.of("modelProposals", false));

        assertThat(planProposal(localOwner(), id).status()).isEqualTo(409);
        assertThat(jobsFrom(id)).isZero();
    }

    @Test
    void thePlannedJobHidesContentBelowThePayloadRole() {
        String id = report(registerSandboxKafka()).get("id").asString();
        settings(Map.of("payloadMinRole", "admin"));

        JsonNode job = planProposal(userIn("local", "operator"), id).json();

        assertThat(job.get("plan").get("samples").get(0).get("value").get("text").isNull()).as(job.toString()).isTrue();
    }

    @Test
    void onlyAnOwnerChangesModelProposals() {
        Client admin = userIn("local", "admin");

        for (String role : List.of("admin", "operator")) {
            Client refused = role.equals("admin") ? admin : userIn("local", role);
            assertThat(refused.patch(SETTINGS, "{\"modelProposals\":false}").status()).as(role).isEqualTo(403);
        }

        assertThat(get(SETTINGS).json().get("modelProposals").asBoolean()).isTrue();
    }

    /** The setting can be turned off between planning and approval: the job from a proposal then cannot be approved. */
    @Test
    void aProductionProposalCannotBeApprovedOnceTheSecondApproverIsOff() {
        settings(Map.of("requireSecondApprover", true));
        String id = report(registerKafka()).get("id").asString();
        Client planner = userIn("local", "admin");
        Response planned = planProposal(planner, id);
        assertThat(planned.status()).as(planned.body()).isEqualTo(201);
        String approve = REPLAYS + "/" + planned.json().get("id").asString() + "/approve";
        String confirm = JSON.writeValueAsString(Map.of("confirmTopic", target));
        settings(Map.of("requireSecondApprover", false));

        for (Client approver : List.of(planner, userIn("local", "admin"))) {
            Response r = approver.post(approve, confirm);
            assertThat(r.status()).as(r.body()).isEqualTo(409);
            assertThat(r.body()).contains("by hand");
        }

        assertThat(job(planned.json().get("id").asString()).get("status").asString()).isEqualTo("planned");
    }

    /** ADR-0038: the other kind of proposal, on a group that consumes the topic. */
    @Test
    void anOffsetResetProposalBecomesAPendingRequestMarkedAsTheModels() {
        String group = "prop-group-" + UUID.randomUUID().toString().substring(0, 8);
        KafkaFixture.commit(group, source, Map.of(0, 2L));
        API.always(answer(Map.of("summary", "s", "hypotheses", List.of(), "proposal", Map.of("kind", "offset-reset",
                "group", group, "topic", source, "target", "latest", "reason", "Skip the poison record."))));
        String cluster = registerSandboxKafka();
        JsonNode report = report(cluster);
        String id = report.get("id").asString();
        assertThat(report.get("model").get("proposal").get("kind").asString()).as(report.get("model").toString())
                .isEqualTo("offset-reset");
        Client operator = userIn("local", "operator");
        assertThat(planProposal(operator, id).status()).isEqualTo(404);

        Response r = operator.post(REPORTS + id + "/proposal/offset-reset", null);

        assertThat(r.status()).as(r.body()).isEqualTo(201);
        JsonNode reset = r.json();
        assertThat(reset.get("status").asString()).isEqualTo("pending");
        assertThat(reset.get("proposedByModel").asBoolean()).isTrue();
        assertThat(reset.get("proposalReportId").asString()).isEqualTo(id);
        assertThat(reset.get("plan").get("skipped").asLong()).isEqualTo(4);
        assertThat(r.header("Location")).endsWith("/offset-resets/" + reset.get("id").asString());
        assertThat(KafkaFixture.committed(group, source)).containsExactly(Map.entry(0, 2L));
        JsonNode proposal = reread(cluster, id).get("proposal");
        assertThat(proposal.get("status").asString()).isEqualTo("planned");
        assertThat(proposal.get("offsetResetId").asString()).isEqualTo(reset.get("id").asString());
        assertThat(operator.post(REPORTS + id + "/proposal/offset-reset", null).status()).isEqualTo(409);

        // The report a request was made from outlives retention.
        ownerTx(workspaceId("local"), j -> j.sql("update diagnostic_reports set started_at = started_at"
                + " - interval '90 days' where id = :a").param("a", UUID.fromString(id)).update());
        retention.purge();
        assertThat(reread(cluster, id).get("proposal").get("status").asString()).isEqualTo("planned");
    }
}
