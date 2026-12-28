package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Turns a stored event into the request of one format, and signs the JSON format (docs/webhooks.md). */
@Component
public class WebhookMessages {

    record Message(Map<String, String> headers, byte[] body) {}

    private final JsonMapper json;

    public WebhookMessages(JsonMapper json) {
        this.json = json;
    }

    /** {@code secret} is the HMAC key (json), unused (slack) or the routing key (pagerduty). */
    Message render(String format, String secret, UUID deliveryId, String payload, long timestamp) {
        ObjectNode event = (ObjectNode) json.readTree(payload);
        return switch (format) {
            case "slack" -> new Message(Map.of(), bytes(Map.of("text", "*" + text(event, "severity") + "*: "
                    + escape(text(event, "summary")) + "\n" + escape(text(event, "url")))));
            case "pagerduty" -> new Message(Map.of(), bytes(pagerduty(secret, event)));
            default -> signed(secret, deliveryId, event, timestamp);
        };
    }

    private Message signed(String secret, UUID deliveryId, ObjectNode event, long timestamp) {
        ObjectNode body = json.createObjectNode();
        body.put("id", deliveryId.toString());
        event.properties().stream().filter(e -> !e.getKey().equals("dedupKey"))
                .forEach(e -> body.set(e.getKey(), e.getValue()));
        byte[] bytes = json.writeValueAsBytes(body);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("StreamCore-Webhook-Id", deliveryId.toString());
        headers.put("StreamCore-Webhook-Timestamp", Long.toString(timestamp));
        headers.put("StreamCore-Webhook-Signature", "v1=" + signature(secret, timestamp, bytes));
        return new Message(headers, bytes);
    }

    /** Hex HMAC-SHA256 of {@code timestamp + "." + body}. */
    static String signature(String secret, long timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> pagerduty(String routingKey, ObjectNode event) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("summary", text(event, "summary"));
        payload.put("source", "streamcore");
        // PagerDuty knows critical, error, warning and info; ours are a subset.
        payload.put("severity", text(event, "severity"));
        payload.put("timestamp", text(event, "occurredAt"));
        payload.put("custom_details", Map.of("event", text(event, "event"), "url", text(event, "url"),
                "data", event.get("data")));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("routing_key", routingKey);
        body.put("event_action", "trigger");
        body.put("dedup_key", text(event, "dedupKey"));
        body.put("payload", payload);
        return body;
    }

    /** Names are user input: unescaped, one could mention a whole Slack channel. */
    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String text(JsonNode node, String field) {
        return node.get(field).asString();
    }

    private byte[] bytes(Object value) {
        return json.writeValueAsBytes(value);
    }
}
