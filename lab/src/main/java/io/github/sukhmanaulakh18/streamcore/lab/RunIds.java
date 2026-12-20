package io.github.sukhmanaulakh18.streamcore.lab;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Run ids and the names derived from them. A run id made here is a UUIDv7, so its creation time is in the name. */
public final class RunIds {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String UUID_RE = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final Pattern TOPIC = Pattern.compile("lab-(" + UUID_RE + ")-orders(-dlq)?");
    private static final Pattern TABLE = Pattern.compile("lab_effects_([0-9a-f]{32})");

    private RunIds() {}

    public static UUID newRunId() {
        long ms = System.currentTimeMillis();
        long hi = (ms << 16) | 0x7000L | (RANDOM.nextLong() & 0x0FFFL);
        long lo = (RANDOM.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(hi, lo);
    }

    public static String ordersTopic(UUID runId) {
        return "lab-" + runId + "-orders";
    }

    public static String dlqTopic(UUID runId) {
        return "lab-" + runId + "-orders-dlq";
    }

    public static String effectsTable(UUID runId) {
        return "lab_effects_" + runId.toString().replace("-", "");
    }

    public static String groupId(UUID runId) {
        return "lab-" + runId + "-processor";
    }

    public static String proxyName(UUID runId) {
        return "lab-" + runId;
    }

    /** The run id in a topic name made by this lab, or null. */
    public static UUID fromTopic(String topic) {
        Matcher m = TOPIC.matcher(topic);
        return m.matches() ? UUID.fromString(m.group(1)) : null;
    }

    /** The run id in an effects table name made by this lab, or null. */
    public static UUID fromTable(String table) {
        Matcher m = TABLE.matcher(table);
        if (!m.matches()) {
            return null;
        }
        String h = m.group(1);
        return UUID.fromString(h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-"
                + h.substring(16, 20) + "-" + h.substring(20));
    }

    /** Creation time encoded in a UUIDv7 run id; null for other UUID versions. */
    public static Instant createdAt(UUID runId) {
        return runId.version() == 7 ? Instant.ofEpochMilli(runId.getMostSignificantBits() >>> 16) : null;
    }
}
