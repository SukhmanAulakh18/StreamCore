package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCipher;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.WebhookRepository.Claimed;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Sends the outbox. At least once: a process that dies between the POST and the record leaves the row to be sent again
 * after its lease. {@code last_error} is built from fixed texts, so no URL or secret can reach it or the log.
 */
@Component
public class WebhookWorker {

    private static final Logger log = LoggerFactory.getLogger(WebhookWorker.class);

    private final WebhookRepository repository;
    private final WorkspaceTx tx;
    private final CredentialCipher cipher;
    private final WebhookTargets targets;
    private final WebhookSender sender;
    private final WebhookMessages messages;
    private final WebhookProperties properties;
    private final StreamcoreMetrics metrics;
    private final Clock clock;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final AtomicLong pending = new AtomicLong();
    /** Its own thread: a slow receiver must not delay the application's other scheduled tasks. */
    private final ExecutorService executor = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("webhooks").factory());

    public WebhookWorker(WebhookRepository repository, WorkspaceTx tx, CredentialCipher cipher, WebhookTargets targets,
            WebhookSender sender, WebhookMessages messages, WebhookProperties properties, StreamcoreMetrics metrics,
            Clock clock) {
        this.repository = repository;
        this.tx = tx;
        this.cipher = cipher;
        this.targets = targets;
        this.sender = sender;
        this.messages = messages;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
        metrics.webhookPending(pending);
    }

    @Scheduled(fixedDelayString = "${streamcore.webhooks.poll-interval:5s}")
    void poll() {
        if (!properties.workerEnabled() || !busy.compareAndSet(false, true)) {
            return;
        }
        executor.execute(() -> {
            try {
                runOnce();
            } catch (RuntimeException e) {
                log.warn("Webhook delivery round failed: {}", e.getClass().getName());
            } finally {
                busy.set(false);
            }
        });
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /** One round: every workspace with due deliveries, side by side, each limited to the batch size. */
    public void runOnce() {
        Instant now = now();
        try (ExecutorService workspaces = Executors.newVirtualThreadPerTaskExecutor()) {
            for (UUID ws : tx.asWebhookWorker(() -> repository.dueWorkspaces(now))) {
                workspaces.execute(() -> drain(ws));
            }
        }
        pending.set(tx.asWebhookWorker(repository::pending));
    }

    private void drain(UUID ws) {
        Duration lease = properties.connectTimeout().plus(properties.requestTimeout()).plusSeconds(60);
        for (int i = 0; i < properties.batchSize() && !Thread.currentThread().isInterrupted(); i++) {
            Instant now = now();
            Optional<Claimed> claimed = tx.inWorkspace(ws, () -> repository.claim(ws, now, now.plus(lease)));
            if (claimed.isEmpty()) {
                return;
            }
            deliver(ws, claimed.get());
        }
    }

    private void deliver(UUID ws, Claimed d) {
        Integer code = null;
        String error;
        try {
            String secret = new String(cipher.decrypt(ws, d.endpointId(), d.secret()), StandardCharsets.UTF_8);
            // A Slack URL is itself the secret; the stored url column only shows its host.
            URI uri = URI.create(d.format().equals("slack") ? secret : d.url());
            InetAddress address = targets.resolve(uri);
            WebhookMessages.Message message =
                    messages.render(d.format(), secret, d.id(), d.payload(), now().getEpochSecond());
            code = sender.post(uri, address, message.headers(), message.body());
            error = code / 100 == 2 ? null
                    : code / 100 == 3 ? "HTTP " + code + " (redirects are not followed)" : "HTTP " + code;
        } catch (WebhookTargets.Blocked e) {
            error = "blocked: the target is not allowed or does not resolve";
        } catch (SocketTimeoutException e) {
            error = "timed out";
        } catch (IOException e) {
            error = "connection failed (" + e.getClass().getSimpleName() + ")";
        } catch (RuntimeException e) {
            error = "could not be sent (" + e.getClass().getSimpleName() + ")";
        }
        record(ws, d, code, error);
    }

    private void record(UUID ws, Claimed d, Integer code, String error) {
        Instant now = now();
        String status;
        String outcome;
        Instant next = now;
        if (error == null) {
            status = outcome = "delivered";
        } else if (d.attempts() <= properties.retrySchedule().size()) {
            status = "pending";
            outcome = "retry";
            next = now.plus(properties.retrySchedule().get(d.attempts() - 1));
        } else {
            status = outcome = "failed";
        }
        Instant at = next;
        Instant deliveredAt = error == null ? now : null;
        boolean recorded = tx.inWorkspace(ws, () ->
                repository.record(ws, d.id(), d.attempts(), status, at, code, error, deliveredAt));
        if (!recorded) {
            return;
        }
        metrics.webhookDelivery(outcome);
        if (error != null) {
            log.warn("Webhook delivery {} to endpoint {} {} (attempt {}): {}", d.id(), d.endpointId(),
                    status.equals("failed") ? "failed" : "will be retried", d.attempts(), error);
        }
    }

    private Instant now() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    }
}
