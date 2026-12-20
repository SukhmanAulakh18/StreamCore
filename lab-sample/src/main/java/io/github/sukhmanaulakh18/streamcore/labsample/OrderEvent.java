package io.github.sukhmanaulakh18.streamcore.labsample;

import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32C;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The synthetic order event of the lab: an experiment id, a key, a per-key sequence number and a checksum that lets
 * effects be matched to inputs exactly.
 */
public record OrderEvent(String experimentId, String key, long seq, String sku, int qty, long producedAtMs,
        String checksum) {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** CRC32C of {@code experimentId|key|seq|sku|qty}, as 8 lower-case hex digits. */
    public static String checksum(String experimentId, String key, long seq, String sku, int qty) {
        CRC32C crc = new CRC32C();
        crc.update((experimentId + "|" + key + "|" + seq + "|" + sku + "|" + qty).getBytes(StandardCharsets.UTF_8));
        return String.format("%08x", crc.getValue());
    }

    public static OrderEvent create(String experimentId, String key, long seq, String sku, int qty, long producedAtMs) {
        return new OrderEvent(experimentId, key, seq, sku, qty, producedAtMs, checksum(experimentId, key, seq, sku, qty));
    }

    public OrderEvent withProducedAt(long producedAtMs) {
        return new OrderEvent(experimentId, key, seq, sku, qty, producedAtMs, checksum);
    }

    public String toJson() {
        return "{\"experimentId\":" + MAPPER.writeValueAsString(experimentId)
                + ",\"key\":" + MAPPER.writeValueAsString(key)
                + ",\"seq\":" + seq
                + ",\"sku\":" + MAPPER.writeValueAsString(sku)
                + ",\"qty\":" + qty
                + ",\"producedAtMs\":" + producedAtMs
                + ",\"checksum\":\"" + checksum + "\"}";
    }

    /** Thrown for a payload that is not a valid order event. The message is safe to store in a DLQ header. */
    public static final class InvalidEventException extends Exception {
        public InvalidEventException(String message) {
            super(message);
        }
    }

    /** Parses and validates a payload: JSON object, all fields present with the right type, checksum matches. */
    public static OrderEvent parse(byte[] payload) throws InvalidEventException {
        JsonNode n;
        try {
            n = MAPPER.readTree(payload);
        } catch (RuntimeException e) {
            throw new InvalidEventException("malformed_json");
        }
        if (n == null || !n.isObject()) {
            throw new InvalidEventException("not_an_object");
        }
        String experimentId = text(n, "experimentId");
        String key = text(n, "key");
        String sku = text(n, "sku");
        String checksum = text(n, "checksum");
        long seq = integer(n, "seq");
        long qty = integer(n, "qty");
        long producedAt = integer(n, "producedAtMs");
        if (seq < 0 || qty < 0 || qty > Integer.MAX_VALUE) {
            throw new InvalidEventException("out_of_range");
        }
        if (!checksum(experimentId, key, seq, sku, (int) qty).equals(checksum)) {
            throw new InvalidEventException("checksum_mismatch");
        }
        return new OrderEvent(experimentId, key, seq, sku, (int) qty, producedAt, checksum);
    }

    private static String text(JsonNode n, String field) throws InvalidEventException {
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) {
            throw new InvalidEventException("missing_field:" + field);
        }
        if (!v.isString()) {
            throw new InvalidEventException("wrong_type:" + field);
        }
        return v.asString();
    }

    private static long integer(JsonNode n, String field) throws InvalidEventException {
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) {
            throw new InvalidEventException("missing_field:" + field);
        }
        if (!v.isIntegralNumber()) {
            throw new InvalidEventException("wrong_type:" + field);
        }
        return v.asLong();
    }
}
