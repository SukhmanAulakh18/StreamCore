package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Workspace guardrails (ADR-0026): the second approver and payload visibility by role. */
class GuardrailsApiTest extends ReplayTestBase {

    private static final String SECRET = "needle-7f3a";

    /** A fresh workspace with a sandbox and a production cluster (both the test Kafka) and two topics. */
    private record Setup(Tenant tenant, String base, String sandbox, String production, String src, String dst) {}

    private Setup setup() {
        Tenant t = newTenant();
        String base = "/api/v1/workspaces/" + t.slug();
        String src = newTopic("gr-src", 1);
        String dst = newTopic("gr-dst", 1);
        KafkaFixture.produce(src, List.of(
                KafkaFixture.Rec.of("key-" + SECRET, "{\"name\":\"" + SECRET + "\"}"),
                KafkaFixture.Rec.of("key-2", SECRET)));
        return new Setup(t, base, cluster(t.owner(), base, true), cluster(t.owner(), base, false), src, dst);
    }

    private static String cluster(Client owner, String base, boolean sandbox) {
        Response r = owner.post(base + "/clusters", JSON.writeValueAsString(Map.of(
                "name", "c-" + sandbox, "bootstrapServers", kafkaBootstrap(), "isSandbox", sandbox)));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asString();
    }

    private static Response settings(Client c, Setup s, Map<String, Object> body) {
        return c.patch(s.base() + "/settings", JSON.writeValueAsString(body));
    }

    private Client member(Setup s, String role) {
        return userIn(s.tenant().slug(), role);
    }

    private static Response planIn(Client c, Setup s, String target, String filter) {
        return c.send("POST", s.base() + "/replays",
                JSON.writeValueAsString(body(target.equals(s.sandbox()) ? s.sandbox() : s.production(), s.src(), 0, 1, filter,
                        target, s.dst(), null)),
                Map.of("Idempotency-Key", newKey()));
    }

    private static String planned(Client c, Setup s, String target) {
        Response r = planIn(c, s, target, null);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asString();
    }

    private static Response approve(Client c, Setup s, String id) {
        return c.post(s.base() + "/replays/" + id + "/approve", "{\"confirmTopic\":\"" + s.dst() + "\"}");
    }

    private static List<String> audit(Setup s, String target, String column) {
        return ownerTx(workspaceId(s.tenant().slug()), j -> j.sql("select " + column + " from audit_events"
                        + " where target = :t order by id")
                .param("t", target).query(String.class).list());
    }

    // ---- settings ----------------------------------------------------------------------------------------------

    @Test
    void settingsDefaultToOffAndOnlyAnOwnerSessionChangesThemAndTheChangeIsAudited() {
        Setup s = setup();
        Client owner = s.tenant().owner();
        Client viewer = member(s, "viewer");
        Response before = viewer.get(s.base() + "/settings");
        assertThat(before.status()).as(before.body()).isEqualTo(200);
        assertThat(before.json().get("requireSecondApprover").asBoolean()).isFalse();
        assertThat(before.json().get("payloadMinRole").asString()).isEqualTo("viewer");
        assertThat(before.json().get("warning").isNull()).isTrue();

        Client admin = member(s, "admin");
        Map<String, Object> on = Map.of("requireSecondApprover", true);
        assertThat(settings(admin, s, on).status()).isEqualTo(403);
        assertThat(settings(newClient().bearer(apiKey(owner, s.tenant().slug(), "admin")), s, on).status()).isEqualTo(403);
        Response token = owner.post(s.base() + "/tokens", "{\"name\":\"t\",\"role\":\"owner\"}");
        if (token.status() == 201) {
            assertThat(settings(newClient().bearer(token.json().get("token").asString()), s, on).status()).isEqualTo(403);
        }
        assertThat(settings(owner, s, Map.of("payloadMinRole", "root")).status()).isEqualTo(400);
        assertThat(settings(owner, s, Map.of()).status()).isEqualTo(400);

        Response changed = settings(owner, s, Map.of("requireSecondApprover", true, "payloadMinRole", "operator"));
        assertThat(changed.status()).as(changed.body()).isEqualTo(200);
        assertThat(changed.json().get("requireSecondApprover").asBoolean()).isTrue();
        assertThat(changed.json().get("payloadMinRole").asString()).isEqualTo("operator");
        // owner and admin: two possible approvers
        assertThat(changed.json().get("warning").isNull()).isTrue();
        assertThat(audit(s, s.tenant().slug(), "action")).contains("workspace.settings_changed");
        assertThat(String.join(" ", audit(s, s.tenant().slug(), "details::text"))).contains("payloadMinRole", "operator");
    }

    @Test
    void turningTheSecondApproverOnWithOneAdminWarns() {
        Setup s = setup();
        Response r = settings(s.tenant().owner(), s, Map.of("requireSecondApprover", true));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("warning").asString()).contains("second admin");
    }

    // ---- second approver ---------------------------------------------------------------------------------------

    @Test
    void thePlannerCannotApproveAProductionReplayOnceASecondApproverIsRequired() {
        Setup s = setup();
        Client owner = s.tenant().owner();
        Client admin = member(s, "admin");
        assertThat(settings(owner, s, Map.of("requireSecondApprover", true)).status()).isEqualTo(200);

        String mine = planned(admin, s, s.production());
        Response refused = approve(admin, s, mine);
        assertThat(refused.status()).as(refused.body()).isEqualTo(403);
        assertThat(refused.json().get("detail").asString()).containsIgnoringCase("a second admin must approve this replay");
        assertThat(admin.get(s.base() + "/replays/" + mine).json().get("status").asString()).isEqualTo("planned");

        Response ok = approve(owner, s, mine);
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);
        assertThat(ok.json().get("approvedBy").get("email").asString()).isNotEqualTo(admin.email);
        String entry = String.join(" ", audit(s, mine, "details::text"));
        assertThat(entry).contains(admin.email, ok.json().get("approvedBy").get("email").asString());

        // the planner may still reject or cancel
        String rejected = planned(admin, s, s.production());
        assertThat(admin.post(s.base() + "/replays/" + rejected + "/reject", null).status()).isEqualTo(200);
        String cancelled = planned(admin, s, s.production());
        assertThat(approve(owner, s, cancelled).status()).isEqualTo(200);
        assertThat(admin.post(s.base() + "/replays/" + cancelled + "/cancel", null).status()).isIn(200, 409);

        // sandbox replays are unaffected
        String sandbox = planned(admin, s, s.sandbox());
        assertThat(approve(admin, s, sandbox).status()).isEqualTo(200);
    }

    @Test
    void aReplayPlannedWithAKeyBelongsToTheKeysCreator() {
        Setup s = setup();
        Client owner = s.tenant().owner();
        Client admin = member(s, "admin");
        assertThat(settings(owner, s, Map.of("requireSecondApprover", true)).status()).isEqualTo(200);
        Client key = newClient().bearer(apiKey(admin, s.tenant().slug(), "operator"));
        String id = planned(key, s, s.production());
        assertThat(approve(admin, s, id).status()).isEqualTo(403);
        assertThat(approve(owner, s, id).status()).isEqualTo(200);
    }

    @Test
    void withTheDefaultThePlannerApprovesTheirOwnProductionReplay() {
        Setup s = setup();
        Client owner = s.tenant().owner();
        String id = planned(owner, s, s.production());
        assertThat(approve(owner, s, id).status()).isEqualTo(200);
    }

    // ---- payload visibility ------------------------------------------------------------------------------------

    private static Response events(Client c, Setup s, String query) {
        return c.get(s.base() + "/clusters/" + s.sandbox() + "/topics/" + s.src() + "/events?partition=0" + query);
    }

    private static void assertHidden(JsonNode event) {
        assertThat(event.get("redacted").asBoolean()).isTrue();
        for (String field : List.of("key", "value")) {
            assertThat(event.get(field).get("text").isNull()).as(field).isTrue();
            assertThat(event.get(field).get("redacted").asBoolean()).isTrue();
            assertThat(event.get(field).get("sizeBytes").asLong()).isPositive();
            assertThat(event.get(field).get("encoding").asString()).isEqualTo("utf8");
        }
        assertThat(event.get("dlq").isNull()).isTrue();
        assertThat(event.get("offset").isNumber()).isTrue();
        assertThat(event.get("timestamp").asString()).isNotEmpty();
    }

    @Test
    void belowThePayloadRoleEventsDlqEntriesAndReplayPreviewsAreHiddenAndContentFiltersAreRefused() {
        Setup s = setup();
        Client owner = s.tenant().owner();
        Client viewer = member(s, "viewer");
        Client viewerKey = newClient().bearer(apiKey(owner, s.tenant().slug(), "viewer"));
        Client operator = member(s, "operator");

        // default: a viewer sees content and may filter on it
        Response before = events(viewer, s, "&filter=" + SECRET);
        assertThat(before.status()).as(before.body()).isEqualTo(200);
        assertThat(before.body()).contains(SECRET);

        // a filtered replay planned while content was visible to all
        Response plan = planIn(owner, s, s.sandbox(), SECRET);
        assertThat(plan.status()).as(plan.body()).isEqualTo(201);
        String job = s.base() + "/replays/" + plan.json().get("id").asString();

        // a DLQ record with error headers
        String dlq = newTopic("gr-dlq", 1);
        KafkaFixture.produce(dlq, List.of(new KafkaFixture.Rec(0, "k".getBytes(StandardCharsets.UTF_8), ("v-" + SECRET).getBytes(StandardCharsets.UTF_8),
                Map.of("kafka_dlt-exception-message", ("boom " + SECRET).getBytes(StandardCharsets.UTF_8),
                        "kafka_dlt-original-topic", s.src().getBytes(StandardCharsets.UTF_8)))));
        String dlqPath = s.base() + "/clusters/" + s.sandbox() + "/topics/" + dlq + "/events?partition=0";

        assertThat(settings(owner, s, Map.of("payloadMinRole", "operator")).status()).isEqualTo(200);

        for (Client c : List.of(viewer, viewerKey)) {
            Response page = events(c, s, "&fromOffset=0");
            assertThat(page.status()).as(page.body()).isEqualTo(200);
            assertThat(page.body()).doesNotContain(SECRET);
            assertThat(page.json().get("items")).hasSize(2);
            page.json().get("items").forEach(GuardrailsApiTest::assertHidden);
            assertThat(events(c, s, "&filter=" + SECRET).status()).isEqualTo(403);
            assertThat(events(c, s, "&filter=absent").status()).isEqualTo(403);

            Response entries = c.get(dlqPath);
            assertThat(entries.status()).as(entries.body()).isEqualTo(200);
            assertThat(entries.body()).doesNotContain(SECRET);
            JsonNode entry = entries.json().get("items").get(0);
            assertHidden(entry);
            assertThat(entry.get("headers").get(0).get("key").asString()).startsWith("kafka_dlt-");
            assertThat(entry.get("headers").get(0).get("value").get("text").isNull()).isTrue();

            for (Response r : List.of(c.get(job), c.get(s.base() + "/replays"))) {
                assertThat(r.status()).as(r.body()).isEqualTo(200);
                assertThat(r.body()).doesNotContain(SECRET);
            }
            JsonNode preview = c.get(job).json();
            preview.get("plan").get("samples").forEach(GuardrailsApiTest::assertHidden);
            assertThat(preview.get("source").get("filter").isNull()).isTrue();
        }

        for (Response r : List.of(events(operator, s, "&filter=" + SECRET), operator.get(dlqPath), operator.get(job))) {
            assertThat(r.status()).as(r.body()).isEqualTo(200);
            assertThat(r.body()).contains(SECRET);
        }
    }

    @Test
    void replayResponsesToACallerBelowThePayloadRoleAreHiddenToo() {
        Setup s = setup();
        Client owner = s.tenant().owner();
        Client operator = member(s, "operator");
        assertThat(settings(owner, s, Map.of("payloadMinRole", "admin")).status()).isEqualTo(200);

        // the replay count would answer what a filter asks
        assertThat(planIn(operator, s, s.sandbox(), SECRET).status()).isEqualTo(403);

        String key = newKey();
        String json = JSON.writeValueAsString(body(s.sandbox(), s.src(), 0, 1, null, s.sandbox(), s.dst(), null));
        Response created = operator.send("POST", s.base() + "/replays", json, Map.of("Idempotency-Key", key));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        Response again = operator.send("POST", s.base() + "/replays", json, Map.of("Idempotency-Key", key));
        String id = created.json().get("id").asString();
        Response approved = approve(operator, s, id);
        assertThat(approved.status()).as(approved.body()).isEqualTo(200);
        String other = planned(operator, s, s.sandbox());
        Response rejected = operator.post(s.base() + "/replays/" + other + "/reject", null);
        String third = planned(operator, s, s.sandbox());
        assertThat(approve(owner, s, third).status()).isEqualTo(200);
        Response cancelled = operator.post(s.base() + "/replays/" + third + "/cancel", null);

        for (Response r : List.of(created, again, approved, rejected, cancelled)) {
            assertThat(r.body()).doesNotContain(SECRET);
        }
        for (Response r : List.of(created, again, approved, rejected)) {
            r.json().get("plan").get("samples").forEach(GuardrailsApiTest::assertHidden);
        }
    }

    /** The live stream carries lag and offsets only; this keeps it that way. */
    @Test
    void theLiveStreamCarriesNoPayload() throws Exception {
        Setup s = setup();
        assertThat(settings(s.tenant().owner(), s, Map.of("payloadMinRole", "owner")).status()).isEqualTo(200);
        Client viewer = member(s, "viewer");
        HttpRequest request = HttpRequest.newBuilder(URI.create(url(s.base() + "/clusters/" + s.sandbox()
                        + "/stream?intervalSeconds=1")))
                .header("Accept", "text/event-stream").header("Cookie", viewer.cookieHeader())
                .timeout(Duration.ofSeconds(30)).GET().build();
        HttpResponse<java.io.InputStream> response = HttpClient.newHttpClient()
                .send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            while (line != null && !line.startsWith("data:")) {
                line = reader.readLine();
            }
            assertThat(line).contains(s.src()).doesNotContain(SECRET);
        }
    }
}
