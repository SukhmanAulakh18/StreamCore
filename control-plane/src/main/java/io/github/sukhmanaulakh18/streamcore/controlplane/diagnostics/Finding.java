package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import java.util.List;

/**
 * One thing a rule found. {@code nextChecks} is read-only advice text; nothing in a finding is ever executed.
 * {@code runbook} is the anchor of the rule's section in docs/runbooks/kafka-incidents.md, or null.
 */
public record Finding(
        String ruleId, Severity severity, String title, String explanation, List<Evidence> evidence,
        List<String> nextChecks, String runbook) {

    /** Declared most severe first: findings sort by this order. */
    public enum Severity { CRITICAL, WARNING, INFO }

    /**
     * An exact reference and value. {@code kind} is one of {@code topic}, {@code partition}, {@code group} or
     * {@code group-partition}; the fields that do not apply are null. {@code threshold} is the condition compared with.
     */
    public record Evidence(
            String kind, String topic, Integer partition, String group, String metric, String value, String threshold) {}
}
