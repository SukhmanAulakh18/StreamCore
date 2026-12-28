package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository.StoredCredentials;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCipher;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.Keyring;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Manages a workspace's webhook endpoints. Every change is audited; no response or audit entry holds a secret. */
@Service
public class WebhookService {

    static final String PAGERDUTY_URL = "https://events.pagerduty.com/v2/enqueue";
    private static final int DELIVERIES = 50;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Create(String name, String format, String url, String routingKey, List<String> events) {}

    public record Update(String name, List<String> events, Boolean enabled) {}

    /** {@code secret} is the generated signing secret of a json endpoint, shown only here; otherwise null. */
    public record Created(Webhook webhook, String secret) {}

    private final WebhookRepository repository;
    private final WebhookEvents events;
    private final WebhookTargets targets;
    private final WebhookProperties properties;
    private final CredentialCipher cipher;
    private final Keyring keyring;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final Clock clock;

    public WebhookService(WebhookRepository repository, WebhookEvents events, WebhookTargets targets,
            WebhookProperties properties, CredentialCipher cipher, Keyring keyring, WorkspaceTx tx, AuditLog audit,
            Clock clock) {
        this.repository = repository;
        this.events = events;
        this.targets = targets;
        this.properties = properties;
        this.cipher = cipher;
        this.keyring = keyring;
        this.tx = tx;
        this.audit = audit;
        this.clock = clock;
    }

    public List<Webhook> list(UUID ws) {
        return tx.inWorkspace(ws, () -> repository.list(ws));
    }

    /** Whether the operator allows any webhook host at all. */
    public boolean anyHostAllowed() {
        return properties.allowedHosts().stream().anyMatch(h -> !h.isBlank());
    }

    public Webhook get(UUID ws, UUID id) {
        return tx.inWorkspace(ws, () -> load(ws, id));
    }

    public Created create(UUID ws, UUID userId, Create body) {
        String name = name(body.name());
        List<String> subscribed = subscribed(body.events());
        String format = body.format() == null ? "json" : body.format();
        String secret;
        String shown = null;
        URI uri;
        String storedUrl;
        switch (format) {
            case "json" -> {
                noRoutingKey(body);
                uri = targets.require(body.url());
                storedUrl = uri.toString();
                byte[] random = new byte[32];
                RANDOM.nextBytes(random);
                secret = shown = "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            }
            case "slack" -> {
                noRoutingKey(body);
                uri = targets.require(body.url());
                secret = uri.toString();
                storedUrl = uri.getScheme() + "://" + uri.getRawAuthority() + "/…";
            }
            case "pagerduty" -> {
                secret = body.routingKey() == null ? "" : body.routingKey().strip();
                if (!secret.matches("[A-Za-z0-9_-]{16,128}")) {
                    throw ApiException.validation("routingKey", "Must be an Events API v2 integration key.");
                }
                uri = targets.require(body.url() == null || body.url().isBlank() ? PAGERDUTY_URL : body.url());
                storedUrl = uri.toString();
            }
            default -> throw ApiException.validation("format", "Must be json, slack or pagerduty.");
        }
        if (keyring.isEmpty()) {
            throw ApiException.unprocessable("No encryption keyring is configured, so the secret cannot be stored.");
        }
        UUID id = UUID.randomUUID();
        byte[] envelope = cipher.encrypt(ws, id, secret.getBytes(StandardCharsets.UTF_8));
        StoredCredentials stored = new StoredCredentials(envelope, cipher.keyId(envelope));
        Webhook webhook = new Webhook(id, name, storedUrl, format, subscribed, true, now(), null);
        String host = uri.getHost();
        tx.inWorkspace(ws, () -> {
            repository.lockWorkspace(ws);
            if (repository.count(ws) >= properties.maxEndpointsPerWorkspace()) {
                throw ApiException.conflict("A workspace can have at most " + properties.maxEndpointsPerWorkspace()
                        + " webhooks.");
            }
            repository.insert(ws, webhook, stored, userId);
            audit.append(ws, "webhook.created", id.toString(),
                    Map.of("name", name, "format", format, "host", host, "events", subscribed));
        });
        return new Created(webhook, shown);
    }

    public Webhook update(UUID ws, UUID id, Update body) {
        return tx.inWorkspace(ws, () -> {
            Webhook current = load(ws, id);
            String name = body.name() == null ? current.name() : name(body.name());
            List<String> subscribed = body.events() == null ? current.events() : subscribed(body.events());
            boolean enabled = body.enabled() == null ? current.enabled() : body.enabled();
            repository.update(ws, id, name, subscribed, enabled);
            if (!enabled) {
                repository.failPending(ws, id);
            }
            audit.append(ws, "webhook.updated", id.toString(),
                    Map.of("name", name, "enabled", enabled, "events", subscribed));
            return load(ws, id);
        });
    }

    public void delete(UUID ws, UUID id) {
        tx.inWorkspace(ws, () -> {
            Webhook current = load(ws, id);
            repository.delete(ws, id);
            audit.append(ws, "webhook.deleted", id.toString(), Map.of("name", current.name()));
        });
    }

    /** Enqueues a {@code webhook.test} event for this endpoint; returns the delivery id. */
    public UUID test(UUID ws, UUID id) {
        return tx.inWorkspace(ws, () -> {
            Webhook current = load(ws, id);
            if (!current.enabled()) {
                throw ApiException.conflict("The webhook is disabled. Enable it to send a test.");
            }
            UUID delivery = UUID.randomUUID();
            String payload = events.payload(ws, WebhookEvents.TEST, "info", "Test event from StreamCore", "/members",
                    "streamcore:" + WebhookEvents.TEST + ":" + id, Map.of("webhookId", id, "name", current.name()));
            repository.enqueueFor(ws, id, delivery, WebhookEvents.TEST, payload, now());
            audit.append(ws, "webhook.test_sent", id.toString(), Map.of("deliveryId", delivery.toString()));
            return delivery;
        });
    }

    public List<Webhook.Delivery> deliveries(UUID ws, UUID id) {
        return tx.inWorkspace(ws, () -> {
            load(ws, id);
            return repository.deliveries(ws, id, DELIVERIES);
        });
    }

    private Webhook load(UUID ws, UUID id) {
        return repository.find(ws, id).orElseThrow(() -> ApiException.notFound("Webhook"));
    }

    private static String name(String value) {
        String name = value == null ? "" : value.strip();
        if (name.isEmpty() || name.length() > 64 || name.chars().anyMatch(Character::isISOControl)) {
            throw ApiException.validation("name", "Must be 1 to 64 characters.");
        }
        return name;
    }

    private static List<String> subscribed(List<String> value) {
        if (value == null || value.isEmpty() || !value.stream().allMatch(e -> e != null && WebhookEvents.ALL.contains(e))) {
            throw ApiException.validation("events",
                    "Must hold one or more of " + String.join(", ", WebhookEvents.ALL) + ".");
        }
        return value.stream().distinct().toList();
    }

    private static void noRoutingKey(Create body) {
        if (body.routingKey() != null) {
            throw ApiException.validation("routingKey", "Is only for pagerduty.");
        }
    }

    private Instant now() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    }
}
