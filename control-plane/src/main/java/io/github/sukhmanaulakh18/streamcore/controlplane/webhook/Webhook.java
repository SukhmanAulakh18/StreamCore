package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A webhook endpoint as the API shows it: never its secret. For Slack, {@code url} is only the scheme and host. */
public record Webhook(
        UUID id, String name, String url, String format, List<String> events, boolean enabled, Instant createdAt,
        String lastDeliveryStatus) {

    /** One outbox row, without its payload. */
    public record Delivery(
            UUID id, String event, String status, int attempts, Instant nextAttemptAt, Integer lastStatusCode,
            String lastError, Instant createdAt, Instant deliveredAt) {}
}
