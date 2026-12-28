package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCryptoException;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialMaintenance;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCipher;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.Keyring;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.KeyringKeyWrapper;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.TotpRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.WebhookRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.WebhookWorker;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceRepository;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** The webhook API and the events that fill the outbox, with private addresses blocked (the default). */
class WebhookApiTest extends WebhookTestBase {

    private static final String URL = "https://public.test/hook";

    @Autowired
    WebhookWorker worker;
    @Autowired
    ClusterRepository clusters;
    @Autowired
    WorkspaceRepository workspaces;
    @Autowired
    WorkspaceTx tx;
    @Autowired
    WebhookRepository repository;
    @Autowired
    TotpRepository totp;

    @Test
    void theJsonSecretIsReturnedOnceAndSlackAndPagerDutySecretsNever() {
        Tenant t = newTenant();
        JsonNode json = created(t.owner(), t.slug(), webhook(URL));
        String secret = json.get("secret").asString();
        assertThat(secret).startsWith("whsec_").hasSizeGreaterThan(40);

        Map<String, Object> slack = webhook("https://public.test/services/SLACK-PATH-SECRET");
        slack.put("format", "slack");
        JsonNode slackCreated = created(t.owner(), t.slug(), slack);
        assertThat(slackCreated.get("secret").isNull()).isTrue();
        assertThat(slackCreated.get("webhook").get("url").asString()).isEqualTo("https://public.test/…");

        Map<String, Object> pager = webhook(URL);
        pager.put("format", "pagerduty");
        pager.put("routingKey", "PAGERDUTYROUTINGKEY0123456789");
        JsonNode pagerCreated = created(t.owner(), t.slug(), pager);
        assertThat(pagerCreated.get("secret").isNull()).isTrue();

        String base = webhooks(t.slug());
        String shown = slackCreated.toString() + pagerCreated + t.owner().get(base).body()
                + t.owner().get(base + "/" + id(json)).body()
                + t.owner().patch(base + "/" + id(json), "{\"name\":\"renamed\"}").body()
                + t.owner().get("/api/v1/workspaces/" + t.slug() + "/audit-events").body()
                + ownerTx(workspaceId(t.slug()), j -> j.sql("select string_agg(url || encode(secret_ciphertext, 'escape'),"
                        + " ',') from webhook_endpoints").query(String.class).single());
        assertThat(shown).contains("webhook.created")
                .doesNotContain(secret, "SLACK-PATH-SECRET", "PAGERDUTYROUTINGKEY");
        assertThat(t.owner().get(base).json().get("items")).hasSize(3);
    }

    @Test
    void invalidRequestsAreRefused() {
        Tenant t = newTenant();
        Client owner = t.owner();
        String s = t.slug();
        assertThat(create(owner, s, webhook("http://public.test/hook")).status()).as("http").isEqualTo(400);
        assertThat(create(owner, s, webhook("https://user:pw@public.test/")).status()).as("userinfo").isEqualTo(400);
        assertThat(create(owner, s, webhook("ftp://public.test/")).status()).as("scheme").isEqualTo(400);
        assertThat(create(owner, s, webhook(URL, "audit.anchor_failed")).status()).as("event").isEqualTo(400);
        assertThat(create(owner, s, webhook(URL, "webhook.test")).status()).as("test event").isEqualTo(400);
        Map<String, Object> pager = webhook(URL);
        pager.put("format", "pagerduty");
        assertThat(create(owner, s, pager).status()).as("no routing key").isEqualTo(400);
        Response notListed = create(owner, s, webhook("https://not-listed.example/hook"));
        assertThat(notListed.status()).as("allowlist").isEqualTo(422);
        // The refused host came from "url", so that is the field the problem names.
        assertThat(notListed.json().get("errors").get(0).get("field").asString()).isEqualTo("url");
        assertThat(owner.get(webhooks(s)).json().get("items")).isEmpty();
        assertThat(owner.get(webhooks(s)).json().get("hostsAllowed").asBoolean()).isTrue();

        for (int i = 0; i < 10; i++) {
            created(owner, s, webhook(URL));
        }
        assertThat(create(owner, s, webhook(URL)).status()).as("limit").isEqualTo(409);
    }

    @Test
    void theWebhookAndClusterAllowlistsAreSeparate() throws UnknownHostException {
        Tenant t = newTenant();
        String clusterUrl = "/api/v1/workspaces/" + t.slug() + "/clusters";
        Response cluster = t.owner().post(clusterUrl, JSON.writeValueAsString(
                Map.of("name", "not-a-broker", "bootstrapServers", PUBLIC + ":9092")));
        assertThat(cluster.status()).as("webhook host as cluster " + cluster.body()).isEqualTo(422);
        assertThat(cluster.body()).contains("allowlist");

        // "kafka" is on the cluster list only; it resolves to a public address, so only the list can refuse it.
        resolves("kafka", "93.184.216.34");
        Response hook = create(t.owner(), t.slug(), webhook("https://kafka/hook"));
        assertThat(hook.status()).as("cluster host as webhook " + hook.body()).isEqualTo(422);
        assertThat(hook.body()).contains("not on the webhook allowlist");
    }

    @Test
    void loopbackPrivateAndMetadataTargetsAreRefusedOnCreateEvenWhenAllowlisted() throws UnknownHostException {
        Tenant t = newTenant();
        resolves("rebind.test", "93.184.216.34", "10.1.2.3");
        for (String host : List.of("127.0.0.1", "localhost", "10.0.0.5", "192.168.1.1", "169.254.169.254",
                "100.100.100.200", "[::1]", "receiver.test", "rebind.test")) {
            Response r = create(t.owner(), t.slug(), webhook("https://" + host + "/hook"));
            assertThat(r.status()).as(host + " " + r.body()).isEqualTo(422);
            assertThat(r.body()).as(host).contains("may not reach");
        }
    }

    @Test
    void aHostThatLaterResolvesToAPrivateAddressIsRefusedAtDeliveryTime() throws UnknownHostException {
        Tenant t = newTenant();
        resolves("rebind.test", "93.184.216.34");
        String id = id(created(t.owner(), t.slug(), webhook("https://rebind.test/hook")));
        resolves("rebind.test", "127.0.0.1");
        assertThat(t.owner().post(webhooks(t.slug()) + "/" + id + "/test", null).status()).isEqualTo(202);

        worker.runOnce();

        JsonNode delivery = deliveries(t.owner(), t.slug(), id).get(0);
        assertThat(delivery.get("lastError").asString()).startsWith("blocked:");
        assertThat(delivery.get("status").asString()).isEqualTo("pending");
        assertThat(delivery.get("lastStatusCode").isNull()).isTrue();
    }

    @Test
    void onlyAdminsInAConsoleSessionManageWebhooks() {
        Tenant t = newTenant();
        Client admin = userIn(t.slug(), "admin");
        Client operator = userIn(t.slug(), "operator");
        Client viewer = userIn(t.slug(), "viewer");
        Client key = newClient().bearer(apiKey(admin, t.slug(), "admin"));
        String one = webhooks(t.slug()) + "/" + id(created(admin, t.slug(), webhook(URL)));

        for (Client low : List.of(operator, viewer)) {
            assertThat(low.get(webhooks(t.slug())).status()).isEqualTo(403);
            assertThat(low.get(one).status()).isEqualTo(403);
            assertThat(low.get(one + "/deliveries").status()).isEqualTo(403);
            assertThat(create(low, t.slug(), webhook(URL)).status()).isEqualTo(403);
            assertThat(low.patch(one, "{\"enabled\":false}").status()).isEqualTo(403);
            assertThat(low.post(one + "/test", null).status()).isEqualTo(403);
            assertThat(low.delete(one).status()).isEqualTo(403);
        }
        assertThat(key.get(webhooks(t.slug())).status()).isEqualTo(200);
        assertThat(create(key, t.slug(), webhook(URL)).status()).isEqualTo(403);
        assertThat(key.patch(one, "{\"enabled\":false}").status()).isEqualTo(403);
        assertThat(key.delete(one).status()).isEqualTo(403);
        assertThat(admin.delete(one).status()).isEqualTo(204);
        assertThat(admin.get(one).status()).isEqualTo(404);
    }

    @Test
    void anotherWorkspaceSeesNeitherEndpointsNorDeliveries() {
        Tenant a = newTenant();
        Tenant b = newTenant();
        String id = id(created(a.owner(), a.slug(), webhook(URL)));
        assertThat(a.owner().post(webhooks(a.slug()) + "/" + id + "/test", null).status()).isEqualTo(202);

        String asB = webhooks(b.slug()) + "/" + id;
        assertThat(b.owner().get(webhooks(b.slug())).json().get("items")).isEmpty();
        assertThat(b.owner().get(asB).status()).isEqualTo(404);
        assertThat(b.owner().get(asB + "/deliveries").status()).isEqualTo(404);
        assertThat(b.owner().patch(asB, "{\"enabled\":false}").status()).isEqualTo(404);
        assertThat(b.owner().post(asB + "/test", null).status()).isEqualTo(404);
        assertThat(b.owner().delete(asB).status()).isEqualTo(404);
        assertThat(b.owner().get(webhooks(a.slug())).status()).isEqualTo(404);

        UUID wsA = workspaceId(a.slug());
        UUID wsB = workspaceId(b.slug());
        for (String table : List.of("webhook_endpoints", "webhook_deliveries")) {
            String sql = "select count(*) from " + table + " where workspace_id = :id";
            assertThat(appCount(wsA, sql, wsA)).as(table).isEqualTo(1);
            assertThat(appCount(wsB, sql, wsA)).as(table).isZero();
            assertThat(appCount(null, sql, wsA)).as(table).isZero();
        }
    }

    @Test
    void aTestEventAndADisabledEndpoint() {
        Tenant t = newTenant();
        String id = id(created(t.owner(), t.slug(), webhook(URL)));
        String one = webhooks(t.slug()) + "/" + id;
        assertThat(t.owner().post(one + "/test", null).status()).isEqualTo(202);
        assertThat(payloads(t.slug(), id)).singleElement().satisfies(p -> {
            assertThat(p.get("event").asString()).isEqualTo("webhook.test");
            assertThat(p.get("url").asString()).isEqualTo("/w/" + t.slug() + "/members");
        });

        assertThat(t.owner().patch(one, "{\"enabled\":false}").status()).isEqualTo(200);
        JsonNode closed = deliveries(t.owner(), t.slug(), id).get(0);
        assertThat(closed.get("status").asString()).isEqualTo("failed");
        assertThat(closed.get("lastError").asString()).isEqualTo("endpoint disabled");
        assertThat(t.owner().post(one + "/test", null).status()).isEqualTo(409);
    }

    @Test
    void aReplayThatNeedsASecondApproverIsAnnouncedOnce() {
        Tenant t = newTenant();
        Client owner = t.owner();
        String topic = "hook-src-" + UUID.randomUUID().toString().substring(0, 8);
        String target = topic + "-dst";
        KafkaFixture.createTopic(topic, 1);
        KafkaFixture.createTopic(target, 1);
        KafkaFixture.produce(topic, List.of(KafkaFixture.Rec.of("HOOK-KEY", "HOOK-RECORD-VALUE")));
        String cluster = cluster(t);
        String subscribed = id(created(owner, t.slug(), webhook(URL, "replay.approval_needed")));
        String other = id(created(owner, t.slug(), webhook(URL, "lab.run_finished")));
        String disabled = id(created(owner, t.slug(), webhook(URL, "replay.approval_needed")));
        owner.patch(webhooks(t.slug()) + "/" + disabled, "{\"enabled\":false}");
        String body = JSON.writeValueAsString(ReplayTestBase.body(cluster, topic, 0, 0, null, cluster, target, null));
        String replays = "/api/v1/workspaces/" + t.slug() + "/replays";

        // Without the guardrail nobody else is needed.
        Response first = owner.send("POST", replays, body, Map.of("Idempotency-Key", ReplayTestBase.newKey()));
        assertThat(first.status()).as(first.body()).isEqualTo(201);
        assertThat(payloads(t.slug(), subscribed)).isEmpty();

        assertThat(owner.patch("/api/v1/workspaces/" + t.slug() + "/settings", "{\"requireSecondApprover\":true}")
                .status()).isEqualTo(200);
        String key = ReplayTestBase.newKey();
        Response planned = owner.send("POST", replays, body, Map.of("Idempotency-Key", key));
        assertThat(planned.status()).as(planned.body()).isEqualTo(201);
        owner.send("POST", replays, body, Map.of("Idempotency-Key", key));

        assertThat(payloads(t.slug(), subscribed)).singleElement().satisfies(p -> {
            assertThat(p.get("event").asString()).isEqualTo("replay.approval_needed");
            assertThat(p.get("url").asString())
                    .isEqualTo("/w/" + t.slug() + "/replays/" + planned.json().get("id").asString());
            assertThat(p.get("data").get("targetTopic").asString()).isEqualTo(target);
            assertThat(p.toString()).doesNotContain("HOOK-RECORD-VALUE", "HOOK-KEY");
        });
        assertThat(payloads(t.slug(), other)).isEmpty();
        assertThat(payloads(t.slug(), disabled)).isEmpty();
    }

    @Test
    void aDiagnosticReportWithAWarningIsAnnounced() throws InterruptedException {
        Tenant t = newTenant();
        String topic = "hook-diag-" + UUID.randomUUID().toString().substring(0, 8);
        KafkaFixture.createTopic(topic, 1);
        KafkaFixture.produce(topic, List.of(KafkaFixture.Rec.of("k", "v")));
        try (KafkaConsumer<byte[], byte[]> consumer = KafkaFixture.consumer(topic + "-group")) {
            consumer.subscribe(List.of(topic));
            int read = 0;
            for (int i = 0; i < 100 && read == 0; i++) {
                read += consumer.poll(Duration.ofMillis(200)).count();
            }
            consumer.commitSync();
        }
        KafkaFixture.produce(topic, IntStream.range(0, 3).mapToObj(i -> KafkaFixture.Rec.of("k", "v")).toList());
        String cluster = cluster(t);
        String id = id(created(t.owner(), t.slug(), webhook(URL, "diagnostics.finding")));
        String reports = "/api/v1/workspaces/" + t.slug() + "/clusters/" + cluster + "/diagnostics";

        Response started = t.owner().post(reports, null);
        assertThat(started.status()).as(started.body()).isEqualTo(202);
        String report = started.json().get("id").asString();
        await(t.owner(), reports + "/" + report, "RUNNING");

        assertThat(payloads(t.slug(), id)).singleElement().satisfies(p -> {
            assertThat(p.get("event").asString()).isEqualTo("diagnostics.finding");
            assertThat(p.get("severity").asString()).isIn("warning", "critical");
            assertThat(p.get("data").get("reportId").asString()).isEqualTo(report);
            assertThat(p.get("url").asString())
                    .isEqualTo("/w/" + t.slug() + "/clusters/" + cluster + "/diagnostics/" + report);
        });
    }

    @Test
    void aFinishedLabRunIsAnnounced() throws InterruptedException {
        Tenant t = newTenant();
        Response registered = t.owner().post("/api/v1/workspaces/" + t.slug() + "/clusters", JSON.writeValueAsString(
                Map.of("name", "sandbox", "bootstrapServers", kafkaBootstrap(), "isSandbox", true)));
        assertThat(registered.status()).as(registered.body()).isEqualTo(201);
        String id = id(created(t.owner(), t.slug(), webhook(URL, "lab.run_finished")));
        String runs = "/api/v1/workspaces/" + t.slug() + "/lab/runs";
        Response started = t.owner().post(runs, JSON.writeValueAsString(Map.of("experiment", "duplicate",
                "clusterId", registered.json().get("id").asString(), "config", Map.of("events", 90,
                        "ratePerSecond", 300, "partitions", 2, "keys", 6, "baselineEvents", 30))));
        assertThat(started.status()).as(started.body()).isEqualTo(202);
        String run = started.json().get("id").asString();
        JsonNode finished = await(t.owner(), runs + "/" + run, "running");

        assertThat(payloads(t.slug(), id)).singleElement().satisfies(p -> {
            assertThat(p.get("event").asString()).isEqualTo("lab.run_finished");
            assertThat(p.get("data").get("status").asString()).isEqualTo(finished.get("status").asString());
            assertThat(p.get("data").get("experiment").asString()).isEqualTo("duplicate");
            assertThat(p.get("url").asString()).isEqualTo("/w/" + t.slug() + "/lab/runs/" + run);
        });
    }

    @Test
    void keyRotationAndTheStartupCheckCoverWebhookSecrets() {
        Tenant t = newTenant();
        String id = id(created(t.owner(), t.slug(), webhook(URL)));
        UUID ws = workspaceId(t.slug());
        String keyId = "select secret_key_id from webhook_endpoints where id = :id";
        String newKey = "test-2:ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=";
        try {
            maintenance(newKey + "," + TEST_KEYRING).rewrapAll();
            String stored = ownerTx(ws, j -> j.sql(keyId).param("id", UUID.fromString(id)).query(String.class).single());
            assertThat(stored)
                    .isEqualTo("test-2");
            assertThatThrownBy(() -> maintenance(TEST_KEYRING).verifyKeyring())
                    .isInstanceOf(CredentialCryptoException.class).hasMessageContaining("test-2");
        } finally {
            maintenance(TEST_KEYRING + "," + newKey).rewrapAll();
        }
        maintenance(TEST_KEYRING).verifyKeyring();
    }

    private CredentialMaintenance maintenance(String keys) {
        Keyring keyring = Keyring.parse(keys);
        return new CredentialMaintenance(keyring, new CredentialCipher(new KeyringKeyWrapper(keyring)), clusters,
                workspaces, tx, repository, totp);
    }

    private String cluster(Tenant t) {
        Response r = t.owner().post("/api/v1/workspaces/" + t.slug() + "/clusters", JSON.writeValueAsString(
                Map.of("name", "c-" + UUID.randomUUID(), "bootstrapServers", kafkaBootstrap())));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asString();
    }

    private static JsonNode await(Client c, String path, String running) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(150).toNanos();
        while (true) {
            JsonNode body = c.get(path).json();
            if (!running.equals(body.get("status").asString())) {
                return body;
            }
            assertThat(System.nanoTime() < deadline).as(body.toString()).isTrue();
            Thread.sleep(200);
        }
    }
}
