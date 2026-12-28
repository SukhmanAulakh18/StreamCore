package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The scheduled worker sends on its own. Every other test calls a round itself, with the schedule off. */
class WebhookScheduleTest extends WebhookTestBase {

    @DynamicPropertySource
    static void scheduled(DynamicPropertyRegistry registry) {
        registry.add("streamcore.test.webhook-worker", () -> "true");
        registry.add("streamcore.webhooks.poll-interval", () -> "200ms");
        registry.add("streamcore.webhooks.allow-http", () -> "true");
        registry.add("streamcore.webhooks.allow-private-addresses", () -> "true");
    }

    @Test
    void aQueuedDeliveryIsSentByTheSchedule() throws InterruptedException {
        try (WebhookReceiver hooks = new WebhookReceiver()) {
            Tenant t = newTenant();
            String id = id(created(t.owner(), t.slug(), webhook(hooks.url("/ok"))));
            assertThat(t.owner().post(webhooks(t.slug()) + "/" + id + "/test", null).status()).isEqualTo(202);
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (!deliveries(t.owner(), t.slug(), id).get(0).get("status").asString().equals("delivered")) {
                assertThat(System.nanoTime() < deadline).isTrue();
                Thread.sleep(100);
            }
        }
    }
}
