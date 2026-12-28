package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import java.util.List;
import java.util.Optional;

/**
 * Whether a topic is a dead letter queue (ADR-0019): an admin's mark wins ({@code true} marks it, {@code false}
 * excludes it); with no mark the name decides. The convention is exactly these case-sensitive suffixes:
 * {@code .dlq}, {@code -dlq}, {@code .DLT}, {@code -dlt}.
 */
public final class DlqRules {

    public static final String MARKED = "marked";
    public static final String CONVENTION = "convention";
    public static final String NO = "no";

    private static final List<String> SUFFIXES = List.of(".dlq", "-dlq", ".DLT", "-dlt");

    private DlqRules() {}

    public static boolean byConvention(String topic) {
        return SUFFIXES.stream().anyMatch(topic::endsWith);
    }

    /** The topic a queue's name says it belongs to: the name without its suffix. Empty for any other name. */
    public static Optional<String> origin(String topic) {
        return SUFFIXES.stream().filter(s -> topic.length() > s.length() && topic.endsWith(s))
                .map(s -> topic.substring(0, topic.length() - s.length())).findFirst();
    }

    /** {@code mark} is null when the topic has no explicit setting. */
    public static String status(String topic, Boolean mark) {
        if (mark != null) {
            return mark ? MARKED : NO;
        }
        return byConvention(topic) ? CONVENTION : NO;
    }
}
