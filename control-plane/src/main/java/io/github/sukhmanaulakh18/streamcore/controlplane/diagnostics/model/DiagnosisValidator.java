package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Rules;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.DlqRules;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * Turns the model's JSON into a {@link Diagnosis}: unknown references and unusable proposals are dropped and strings
 * are bounded. Nothing here executes anything.
 */
final class DiagnosisValidator {

    static final int MAX_HYPOTHESES = 5;
    static final int MAX_CAUSE = 300;
    static final int MAX_TEXT = 600;
    static final int MAX_REASON = 500;
    private static final int MAX_EVIDENCE = 50;

    private DiagnosisValidator() {}

    /**
     * A proposal that does not pass is left out, with a code saying why; the diagnosis is kept either way.
     *
     * @throws IllegalArgumentException if the answer does not have the expected shape.
     */
    static Diagnosis validate(JsonNode answer, DiagnosticSnapshot snapshot, List<Finding> findings) {
        JsonNode list = answer.path("hypotheses");
        if (!list.isArray() || !answer.path("summary").isString()) {
            throw new IllegalArgumentException("not a diagnosis");
        }
        List<Diagnosis.Hypothesis> hypotheses = new ArrayList<>();
        int total = 0;
        for (int i = 0; i < list.size() && i < MAX_HYPOTHESES; i++) {
            JsonNode h = list.get(i);
            List<Diagnosis.EvidenceRef> valid = new ArrayList<>();
            int dropped = 0;
            for (JsonNode e : h.path("evidence")) {
                Diagnosis.EvidenceRef ref = valid.size() < MAX_EVIDENCE ? resolve(e, snapshot) : null;
                if (ref == null) {
                    dropped++;
                } else {
                    valid.add(ref);
                }
            }
            total += dropped;
            String confidence = h.path("confidence").asString("");
            if (!List.of("low", "medium", "high").contains(confidence)) {
                confidence = "low";
            }
            String category = h.path("category").asString("");
            hypotheses.add(new Diagnosis.Hypothesis(clean(h.path("cause").asString(""), MAX_CAUSE),
                    CauseCategory.ALL.contains(category) ? category : null, confidence,
                    valid, clean(h.path("explanation").asString(""), MAX_TEXT), dropped, valid.isEmpty()));
        }
        Proposal proposal = null;
        String proposalDropped = null;
        JsonNode proposed = answer.path("proposal");
        if (!proposed.isMissingNode() && !proposed.isNull()) {
            try {
                proposal = proposal(proposed, snapshot, findings);
            } catch (Refused e) {
                proposalDropped = e.getMessage();
            }
        }
        return new Diagnosis(hypotheses, clean(answer.path("summary").asString(""), MAX_TEXT), runbook(answer),
                total, proposal, proposalDropped);
    }

    /** Why a proposal was refused; the message is the stored code. */
    private static final class Refused extends RuntimeException {
        Refused(String code) {
            super(code, null, false, false);
        }
    }

    /**
     * An offset reset (see {@link #offsetReset}), or a replay out of a dead letter queue that a rule flagged, back into the topic its name says it belongs to, over
     * offsets the queue holds. What the model leaves out is filled in: the fullest partition and everything it holds.
     */
    private static Proposal proposal(JsonNode p, DiagnosticSnapshot snapshot, List<Finding> findings) {
        if (!p.isObject()) {
            throw new Refused("malformed");
        }
        String kind = p.path("kind").asString("");
        if (Proposal.OFFSET_RESET.equals(kind)) {
            return offsetReset(p, snapshot);
        }
        if (!Proposal.REPLAY.equals(kind)) {
            throw new Refused("bad_kind");
        }
        String source = p.path("sourceTopic").asString("");
        String target = p.path("targetTopic").asString("");
        var from = snapshot.topics().stream().filter(t -> t.name().equals(source)).findFirst()
                .orElseThrow(() -> new Refused("unknown_topic"));
        var to = snapshot.topics().stream().filter(t -> t.name().equals(target)).findFirst()
                .orElseThrow(() -> new Refused("unknown_topic"));
        if (findings.stream().noneMatch(f -> f.ruleId().equals(Rules.DLQ_INFLOW.id())
                && f.evidence().stream().anyMatch(e -> source.equals(e.topic())))) {
            throw new Refused("source_not_dlq");
        }
        // Only back where the records came from: any other target could be one the cluster's text talked the model into.
        String origin = DlqRules.origin(source)
                .filter(o -> snapshot.topics().stream().anyMatch(t -> t.name().equals(o)))
                .orElseThrow(() -> new Refused("origin-unknown"));
        if (!origin.equals(target)) {
            throw new Refused("target-not-origin");
        }
        if (to.internal()) {
            throw new Refused("internal_target");
        }
        String reason = p.path("reason").asString("").strip();
        if (!plainText(reason)) {
            throw new Refused("bad_reason");
        }
        Integer wanted = integer(p, "sourcePartition");
        var partition = from.partitions().stream()
                .filter(x -> x.endOffset2() > x.startOffset())
                .filter(x -> wanted == null || x.partition() == wanted)
                .max(Comparator.<DiagnosticSnapshot.PartitionPart>comparingLong(x -> x.endOffset2() - x.startOffset())
                        .thenComparing(x -> -x.partition()))
                .orElseThrow(() -> new Refused("bad_range"));
        long first = offset(p, "fromOffset", partition.startOffset());
        long last = offset(p, "toOffset", partition.endOffset2() - 1);
        if (first < partition.startOffset() || last >= partition.endOffset2() || first > last) {
            throw new Refused("bad_range");
        }
        return new Proposal(Proposal.REPLAY, source, target, partition.partition(), first, last, reason, Proposal.OPEN,
                null);
    }

    /**
     * A reset of a group that the snapshot shows consuming the topic, to one of the targets a model may name: never
     * offsets per partition (ADR-0038).
     */
    private static Proposal offsetReset(JsonNode p, DiagnosticSnapshot snapshot) {
        String group = p.path("group").asString("");
        String topic = p.path("topic").asString("");
        var consumer = snapshot.groups().stream().filter(g -> g.id().equals(group)).findFirst()
                .orElseThrow(() -> new Refused("unknown_group"));
        var consumed = snapshot.topics().stream().filter(t -> t.name().equals(topic)).findFirst()
                .orElseThrow(() -> new Refused("unknown_topic"));
        if (consumed.internal()) {
            throw new Refused("internal_target");
        }
        if (consumer.partitions().stream().noneMatch(x -> x.topic().equals(topic))) {
            throw new Refused("group_not_consuming");
        }
        String target = p.path("target").asString("");
        String timestamp = null;
        Long shift = null;
        switch (target) {
            case "earliest", "latest" -> { }
            case "timestamp" -> {
                try {
                    Instant at = Instant.parse(p.path("timestamp").asString(""));
                    if (at.isBefore(Instant.EPOCH)) {
                        throw new Refused("bad_range");
                    }
                    timestamp = at.toString();
                } catch (DateTimeParseException e) {
                    throw new Refused("bad_range");
                }
            }
            case "shift" -> {
                shift = offset(p, "shift", 0);
                if (shift == 0) {
                    throw new Refused("bad_range");
                }
            }
            default -> throw new Refused("bad_offset_target");
        }
        String reason = p.path("reason").asString("").strip();
        if (!plainText(reason)) {
            throw new Refused("bad_reason");
        }
        return Proposal.offsetReset(group, topic, target, timestamp, shift, reason);
    }

    private static Integer integer(JsonNode p, String field) {
        JsonNode value = p.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isInt()) {
            throw new Refused("bad_range");
        }
        return value.asInt();
    }

    private static long offset(JsonNode p, String field, long otherwise) {
        JsonNode value = p.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return otherwise;
        }
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new Refused("bad_range");
        }
        return value.asLong();
    }

    /** One to {@link #MAX_REASON} characters without control or invisible formatting characters (bidi overrides). */
    private static boolean plainText(String text) {
        return !text.isEmpty() && text.length() <= MAX_REASON && text.codePoints().noneMatch(c -> {
            int type = Character.getType(c);
            return type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE;
        });
    }

    /** An anchor the runbook has, or null when absent; anything else makes the whole answer invalid. */
    private static String runbook(JsonNode answer) {
        JsonNode value = answer.path("runbook");
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isString() || !CauseCategory.RUNBOOKS.contains(value.asString())) {
            throw new IllegalArgumentException("unknown runbook");
        }
        return value.asString();
    }

    /** The reference with only the fields of its kind, or null if the snapshot has no such thing. */
    private static Diagnosis.EvidenceRef resolve(JsonNode e, DiagnosticSnapshot snapshot) {
        String kind = e.path("kind").asString("");
        String topic = e.path("topic").isString() ? e.path("topic").asString() : null;
        String group = e.path("group").isString() ? e.path("group").asString() : null;
        Integer partition = e.path("partition").isInt() ? e.path("partition").asInt() : null;
        boolean found = switch (kind) {
            case "topic" -> snapshot.topics().stream().anyMatch(t -> t.name().equals(topic));
            case "partition" -> snapshot.topics().stream().anyMatch(t -> t.name().equals(topic)
                    && t.partitions().stream().anyMatch(p -> Integer.valueOf(p.partition()).equals(partition)));
            case "group" -> snapshot.groups().stream().anyMatch(g -> g.id().equals(group));
            case "group-partition" -> snapshot.groups().stream().anyMatch(g -> g.id().equals(group)
                    && g.partitions().stream().anyMatch(p -> p.topic().equals(topic)
                            && Integer.valueOf(p.partition()).equals(partition)));
            default -> false;
        };
        if (!found) {
            return null;
        }
        return switch (kind) {
            case "topic" -> new Diagnosis.EvidenceRef(kind, topic, null, null);
            case "partition" -> new Diagnosis.EvidenceRef(kind, topic, partition, null);
            case "group" -> new Diagnosis.EvidenceRef(kind, null, null, group);
            default -> new Diagnosis.EvidenceRef(kind, topic, partition, group);
        };
    }

    /**
     * At most {@code max} chars, without NUL or unpaired surrogates: PostgreSQL's jsonb rejects both, and a model's
     * text must never stop the report from being stored.
     */
    static String clean(String text, int max) {
        StringBuilder out = new StringBuilder(Math.min(text.length(), max));
        for (int i = 0; i < text.length(); ) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (c == 0 || (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)) {
                continue;
            }
            if (out.length() + Character.charCount(c) > max) {
                break;
            }
            out.appendCodePoint(c);
        }
        return out.toString();
    }
}
