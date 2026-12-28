package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** Turns the model's JSON into a {@link Diagnosis}: unknown references are dropped and strings are bounded. */
final class DiagnosisValidator {

    static final int MAX_HYPOTHESES = 5;
    static final int MAX_CAUSE = 300;
    static final int MAX_TEXT = 600;
    private static final int MAX_EVIDENCE = 50;

    private DiagnosisValidator() {}

    /** @throws IllegalArgumentException if the answer does not have the expected shape. */
    static Diagnosis validate(JsonNode answer, DiagnosticSnapshot snapshot) {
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
        return new Diagnosis(hypotheses, clean(answer.path("summary").asString(""), MAX_TEXT), runbook(answer),
                total);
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
