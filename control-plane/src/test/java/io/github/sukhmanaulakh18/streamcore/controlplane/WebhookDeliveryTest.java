package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.WebhookWorker;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/** Sending the outbox to a local receiver, which needs the operator to allow private addresses. */
@TestPropertySource(properties = {
        "streamcore.webhooks.allow-http=true",
        "streamcore.webhooks.allow-private-addresses=true",
        "streamcore.webhooks.retry-schedule=1h,2h",
        "streamcore.webhooks.request-timeout=2s"})
@ExtendWith(OutputCaptureExtension.class)
class WebhookDeliveryTest extends WebhookTestBase {

    private static final WebhookReceiver HOOKS = new WebhookReceiver();

    @Autowired
    WebhookWorker worker;
    @Autowired
    MeterRegistry meters;

    private Tenant tenant;

    @AfterAll
    static void stop() {
        HOOKS.close();
    }

    @BeforeEach
    void fresh() {
        HOOKS.reset();
        // Nothing another test left behind may be sent during this one.
        OWNER.sql("truncate webhook_endpoints cascade").update();
        tenant = newTenant();
    }

    private String endpoint(String path) {
        return id(created(tenant.owner(), tenant.slug(), webhook(HOOKS.url(path))));
    }

    private void sendTest(String id) {
        Response r = tenant.owner().post(webhooks(tenant.slug()) + "/" + id + "/test", null);
        assertThat(r.status()).as(r.body()).isEqualTo(202);
    }

    private JsonNode latest(String id) {
        return deliveries(tenant.owner(), tenant.slug(), id).get(0);
    }

    private void makeDue() {
        ownerTx(workspaceId(tenant.slug()), j -> j.sql(
                "update webhook_deliveries set next_attempt_at = now() where status = 'pending'").update());
    }

    private double count(String outcome) {
        return meters.counter("streamcore.webhook.deliveries", "outcome", outcome).count();
    }

    @Test
    void aDeliveryIsSignedSoThatTheReceiverCanVerifyIt() throws Exception {
        JsonNode created = created(tenant.owner(), tenant.slug(), webhook(HOOKS.url("/ok?team=a")));
        String secret = created.get("secret").asString();
        sendTest(id(created));
        double delivered = count("delivered");
        long before = Instant.now().getEpochSecond();

        worker.runOnce();

        WebhookReceiver.Request request = HOOKS.requests().get(0);
        assertThat(HOOKS.requests()).hasSize(1);
        assertThat(request.path()).isEqualTo("/ok?team=a");
        assertThat(request.header("Host")).startsWith(RECEIVER + ":");
        long timestamp = Long.parseLong(request.header("StreamCore-Webhook-Timestamp"));
        assertThat(timestamp).isBetween(before - 1, Instant.now().getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
        String expected = "v1=" + HexFormat.of().formatHex(mac.doFinal(request.body()));
        assertThat(request.header("StreamCore-Webhook-Signature")).isEqualTo(expected);

        JsonNode body = JSON.readTree(request.body());
        assertThat(body.get("id").asString()).isEqualTo(request.header("StreamCore-Webhook-Id"));
        assertThat(body.get("event").asString()).isEqualTo("webhook.test");
        JsonNode row = latest(id(created));
        assertThat(row.get("id").asString()).isEqualTo(request.header("StreamCore-Webhook-Id"));
        assertThat(row.get("status").asString()).isEqualTo("delivered");
        assertThat(row.get("lastStatusCode").asInt()).isEqualTo(200);
        assertThat(row.get("attempts").asInt()).isEqualTo(1);
        assertThat(row.get("deliveredAt").isNull()).isFalse();
        assertThat(count("delivered")).isEqualTo(delivered + 1);

        worker.runOnce();
        assertThat(HOOKS.requests()).as("delivered rows are not sent again").hasSize(1);
    }

    @Test
    void aFailureIsRetriedWithBackoffAndThenGivenUp(CapturedOutput output) {
        JsonNode created = created(tenant.owner(), tenant.slug(), webhook(HOOKS.url("/fail")));
        String secret = created.get("secret").asString();
        String id = id(created);
        sendTest(id);
        double retried = count("retry");
        double failed = count("failed");

        for (Duration wait : List.of(Duration.ofHours(1), Duration.ofHours(2))) {
            Instant before = Instant.now();
            worker.runOnce();
            JsonNode row = latest(id);
            assertThat(row.get("status").asString()).isEqualTo("pending");
            assertThat(Instant.parse(row.get("nextAttemptAt").asString()))
                    .isBetween(before.plus(wait).minusSeconds(1), Instant.now().plus(wait));
            int sent = HOOKS.requests().size();
            worker.runOnce();
            assertThat(HOOKS.requests()).as("not due yet").hasSize(sent);
            assertThat(meters.get("streamcore.webhook.pending").gauge().value()).isEqualTo(1);
            makeDue();
        }
        worker.runOnce();
        makeDue();
        worker.runOnce();

        assertThat(HOOKS.requests()).hasSize(3);
        JsonNode row = latest(id);
        assertThat(row.get("status").asString()).isEqualTo("failed");
        assertThat(row.get("attempts").asInt()).isEqualTo(3);
        assertThat(row.get("lastStatusCode").asInt()).isEqualTo(500);
        assertThat(row.get("lastError").asString()).isEqualTo("HTTP 500");
        assertThat(count("retry")).isEqualTo(retried + 2);
        assertThat(count("failed")).isEqualTo(failed + 1);
        assertThat(meters.get("streamcore.webhook.pending").gauge().value()).isZero();
        assertThat(output.getAll()).contains("Webhook delivery").doesNotContain(secret);
    }

    @Test
    void aRedirectIsNotFollowed() {
        String id = endpoint("/redirect");
        sendTest(id);
        worker.runOnce();
        assertThat(HOOKS.requests()).extracting(WebhookReceiver.Request::path).containsExactly("/redirect");
        assertThat(latest(id).get("status").asString()).isEqualTo("pending");
        assertThat(latest(id).get("lastError").asString()).isEqualTo("HTTP 302 (redirects are not followed)");
    }

    @Test
    void aReceiverThatDoesNotAnswerTimesOut() {
        String id = endpoint("/slow");
        sendTest(id);
        long start = System.nanoTime();
        worker.runOnce();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
        assertThat(latest(id).get("lastError").asString()).isEqualTo("timed out");
    }

    @Test
    void workersRunningTogetherSendEveryRowExactlyOnce() {
        String id = endpoint("/pause");
        for (int i = 0; i < 16; i++) {
            sendTest(id);
        }
        List<CompletableFuture<Void>> workers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            workers.add(CompletableFuture.runAsync(worker::runOnce));
        }
        workers.forEach(CompletableFuture::join);
        assertThat(HOOKS.requests()).extracting(r -> r.header("StreamCore-Webhook-Id"))
                .hasSize(16).doesNotHaveDuplicates();
    }

    @Test
    void aRowAnotherWorkerHoldsIsSkippedNotWaitedFor() throws Exception {
        String id = endpoint("/ok");
        sendTest(id);
        sendTest(id);
        UUID ws = workspaceId(tenant.slug());
        UUID held = ownerTx(ws, j -> j.sql("select id from webhook_deliveries order by next_attempt_at, id limit 1")
                .query(UUID.class).single());
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> ownerTx(ws, j -> {
            j.sql("select id from webhook_deliveries where id = :id for update").param("id", held)
                    .query(UUID.class).single();
            locked.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        try {
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            CompletableFuture.runAsync(worker::runOnce).get(10, TimeUnit.SECONDS);
            assertThat(HOOKS.requests()).extracting(r -> r.header("StreamCore-Webhook-Id"))
                    .hasSize(1).doesNotContain(held.toString());
        } finally {
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void slackGetsEscapedTextAndPagerDutyAnEventWithTheRoutingKey() {
        Map<String, Object> slack = webhook(HOOKS.url("/services/SLACK-PATH-SECRET"));
        slack.put("format", "slack");
        String slackId = id(created(tenant.owner(), tenant.slug(), slack));
        Map<String, Object> pager = webhook(HOOKS.url("/pagerduty"));
        pager.put("format", "pagerduty");
        pager.put("routingKey", "PAGERDUTYROUTINGKEY0123456789");
        String pagerId = id(created(tenant.owner(), tenant.slug(), pager));
        sendTest(slackId);
        sendTest(pagerId);
        ownerTx(workspaceId(tenant.slug()), j -> j.sql("update webhook_endpoints set enabled = true").update());

        worker.runOnce();

        Map<String, WebhookReceiver.Request> byPath = new java.util.HashMap<>();
        HOOKS.requests().forEach(r -> byPath.put(r.path(), r));
        WebhookReceiver.Request toSlack = byPath.get("/services/SLACK-PATH-SECRET");
        JsonNode text = JSON.readTree(toSlack.body());
        assertThat(text.size()).isEqualTo(1);
        assertThat(text.get("text").asString()).contains("Test event from StreamCore", "/w/" + tenant.slug());
        assertThat(toSlack.header("StreamCore-Webhook-Signature")).isNull();

        JsonNode event = JSON.readTree(byPath.get("/pagerduty").body());
        assertThat(event.get("routing_key").asString()).isEqualTo("PAGERDUTYROUTINGKEY0123456789");
        assertThat(event.get("event_action").asString()).isEqualTo("trigger");
        assertThat(event.get("dedup_key").asString()).isEqualTo("streamcore:webhook.test:" + pagerId);
        assertThat(event.get("payload").get("severity").asString()).isEqualTo("info");
        assertThat(event.get("payload").get("source").asString()).isEqualTo("streamcore");
    }

    @Test
    void aHostRemovedFromDnsIsAConnectionThatIsNeverMade() throws UnknownHostException {
        String id = endpoint("/ok");
        sendTest(id);
        resolves(RECEIVER, "169.254.169.254");
        worker.runOnce();
        assertThat(HOOKS.requests()).isEmpty();
        assertThat(latest(id).get("lastError").asString()).startsWith("blocked:");
    }
}
