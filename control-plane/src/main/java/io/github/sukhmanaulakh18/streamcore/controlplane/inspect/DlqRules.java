package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

/**
 * Whether a topic is a dead letter queue (ADR-0019): an admin's mark wins ({@code true} marks it, {@code false}
 * excludes it); with no mark the name decides. The convention is exactly these case-sensitive suffixes:
 * {@code .dlq}, {@code -dlq}, {@code .DLT}, {@code -dlt}.
 */
public final class DlqRules {

    public static final String MARKED = "marked";
    public static final String CONVENTION = "convention";
    public static final String NO = "no";

    private DlqRules() {}

    public static boolean byConvention(String topic) {
        return topic.endsWith(".dlq") || topic.endsWith("-dlq") || topic.endsWith(".DLT") || topic.endsWith("-dlt");
    }

    /** {@code mark} is null when the topic has no explicit setting. */
    public static String status(String topic, Boolean mark) {
        if (mark != null) {
            return mark ? MARKED : NO;
        }
        return byConvention(topic) ? CONVENTION : NO;
    }
}
