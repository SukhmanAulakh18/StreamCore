package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Rules;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Thresholds;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Which proposals survive (ADR-0028), and the code recorded for each that does not. */
class ProposalValidationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** orders.dlq holds 10 records in partition 0 and 30 in partition 1; empty.dlq holds none. */
    private static final DiagnosticSnapshot SNAPSHOT = new DiagnosticSnapshot(
            "c1", Instant.EPOCH, Instant.EPOCH.plusSeconds(15), 15_000, new DiagnosticSnapshot.ClusterPart(1, 1),
            List.of(topic("orders", false, false, part(0, 0, 5)),
                    topic("__consumer_offsets", true, false, part(0, 0, 5)),
                    topic("orders.dlq", false, true, part(0, 100, 110), part(1, 0, 30), part(2, 7, 7)),
                    topic("empty.dlq", false, true, part(0, 0, 0)),
                    topic("payments", false, false, part(0, 0, 5)),
                    // Marked as a queue by an admin, with a name that says nothing about where its records came from.
                    topic("parking", false, true, part(0, 0, 3)),
                    topic("ghost.dlq", false, true, part(0, 0, 3)),
                    topic("__consumer_offsets.dlq", false, true, part(0, 0, 3))),
            List.of(new DiagnosticSnapshot.GroupPart("mailer", "STABLE", "STABLE", 1, List.of(
                    new DiagnosticSnapshot.GroupPartition("orders", 0, 2L, 2L, 5L, 5L, "m"),
                    new DiagnosticSnapshot.GroupPartition("__consumer_offsets", 0, 2L, 2L, 5L, 5L, "m")))),
            new DiagnosticSnapshot.Limits(10, 10, false, false));
    private static final List<Finding> FINDINGS = Rules.evaluate(SNAPSHOT, Thresholds.DEFAULTS);

    private static DiagnosticSnapshot.TopicPart topic(String name, boolean internal, boolean dlq,
            DiagnosticSnapshot.PartitionPart... partitions) {
        return new DiagnosticSnapshot.TopicPart(name, internal, dlq, List.of(partitions));
    }

    private static DiagnosticSnapshot.PartitionPart part(int partition, long start, long end) {
        return new DiagnosticSnapshot.PartitionPart(partition, 1, List.of(1), List.of(1), start, end, end);
    }

    /** A good proposal with the given fields changed; a null value removes the field. */
    private static Map<String, Object> proposal(Object... changes) {
        Map<String, Object> p = new HashMap<>(Map.of("kind", "replay", "sourceTopic", "orders.dlq",
                "targetTopic", "orders", "reason", "The failures have stopped."));
        for (int i = 0; i < changes.length; i += 2) {
            if (changes[i + 1] == null) {
                p.remove((String) changes[i]);
            } else {
                p.put((String) changes[i], changes[i + 1]);
            }
        }
        return p;
    }

    private static Diagnosis validate(Object proposal) {
        Map<String, Object> answer = Map.of("hypotheses", List.of(), "summary", "s", "proposal", proposal);
        return DiagnosisValidator.validate(JSON.valueToTree(answer), SNAPSHOT, FINDINGS);
    }

    private static void assertDropped(Object proposal, String code) {
        Diagnosis d = validate(proposal);
        assertThat(d.proposal()).as(code).isNull();
        assertThat(d.proposalDropped()).isEqualTo(code);
        assertThat(d.summary()).isEqualTo("s");
    }

    @Test
    void aValidProposalIsKeptOverTheFullestPartition() {
        Diagnosis d = validate(proposal());

        assertThat(d.proposal()).isEqualTo(new Proposal("replay", "orders.dlq", "orders", 1, 0, 29,
                "The failures have stopped.", "open", null));
        assertThat(d.proposalDropped()).isNull();
    }

    @Test
    void aNamedPartitionAndRangeAreKept() {
        Proposal p = validate(proposal("sourcePartition", 0, "fromOffset", 102, "toOffset", 105)).proposal();

        assertThat(List.of((long) p.sourcePartition(), p.fromOffset(), p.toOffset())).containsExactly(0L, 102L, 105L);
    }

    @Test
    void anAnswerWithoutAProposalHasNeither() {
        Diagnosis d = DiagnosisValidator.validate(
                JSON.valueToTree(Map.of("hypotheses", List.of(), "summary", "s")), SNAPSHOT, FINDINGS);

        assertThat(d.proposal()).isNull();
        assertThat(d.proposalDropped()).isNull();
    }

    @Test
    void everyOtherProposalIsDroppedWithItsCode() {
        assertDropped("replay it all", "malformed");
        assertDropped(proposal("kind", "delete_topic"), "bad_kind");
        assertDropped(proposal("sourceTopic", "nowhere.dlq"), "unknown_topic");
        assertDropped(proposal("targetTopic", "nowhere"), "unknown_topic");
        assertDropped(proposal("sourceTopic", "orders", "targetTopic", "orders.dlq"), "source_not_dlq");
        // A dead letter queue the rules did not flag: it holds nothing.
        assertDropped(proposal("sourceTopic", "empty.dlq"), "source_not_dlq");
        assertDropped(proposal("targetTopic", "orders.dlq"), "target-not-origin");
        assertDropped(proposal("sourceTopic", "__consumer_offsets.dlq", "targetTopic", "__consumer_offsets"),
                "internal_target");
        assertDropped(proposal("sourcePartition", 9), "bad_range");
        assertDropped(proposal("sourcePartition", 2), "bad_range");
        assertDropped(proposal("sourcePartition", 0, "fromOffset", 99), "bad_range");
        assertDropped(proposal("sourcePartition", 0, "toOffset", 110), "bad_range");
        assertDropped(proposal("sourcePartition", 0, "fromOffset", 105, "toOffset", 104), "bad_range");
        assertDropped(proposal("fromOffset", "0"), "bad_range");
    }

    /** Text in the cluster may name any existing topic as the target; only the queue's own origin is accepted. */
    @Test
    void theTargetMustBeTheQueuesOrigin() {
        assertDropped(proposal("targetTopic", "payments", "reason", "A topic name asked for it."),
                "target-not-origin");
        assertDropped(proposal("sourceTopic", "parking"), "origin-unknown");
        // The name gives an origin the cluster does not have.
        assertDropped(proposal("sourceTopic", "ghost.dlq"), "origin-unknown");
    }

    @Test
    void theReasonMustBeShortPlainText() {
        assertThat(validate(proposal("reason", "r".repeat(500))).proposal()).isNotNull();
        assertDropped(proposal("reason", "r".repeat(501)), "bad_reason");
        assertDropped(proposal("reason", "   "), "bad_reason");
        assertDropped(proposal("reason", null), "bad_reason");
        assertDropped(proposal("reason", "safe\u202eevil"), "bad_reason");
        assertDropped(proposal("reason", "a\u0000b"), "bad_reason");
    }

    private static Map<String, Object> reset(Object... changes) {
        Map<String, Object> p = new HashMap<>(Map.of("kind", "offset-reset", "group", "mailer", "topic", "orders",
                "target", "latest", "reason", "Stuck on one record."));
        for (int i = 0; i < changes.length; i += 2) {
            p.put((String) changes[i], changes[i + 1]);
        }
        return p;
    }

    @Test
    void anOffsetResetOfAConsumingGroupIsKept() {
        assertThat(validate(reset()).proposal()).isEqualTo(Proposal.offsetReset("mailer", "orders", "latest", null,
                null, "Stuck on one record."));
        assertThat(validate(reset("target", "shift", "shift", -3)).proposal().shift()).isEqualTo(-3L);
        assertThat(validate(reset("target", "timestamp", "timestamp", "2026-01-01T00:00:00Z")).proposal().timestamp())
                .isEqualTo("2026-01-01T00:00:00Z");
    }

    @Test
    void anOffsetResetTheSnapshotDoesNotSupportIsDropped() {
        assertDropped(reset("group", "nobody"), "unknown_group");
        assertDropped(reset("topic", "nowhere"), "unknown_topic");
        assertDropped(reset("topic", "payments"), "group_not_consuming");
        assertDropped(reset("topic", "__consumer_offsets"), "internal_target");
        // Offsets per partition are never the model's to choose.
        assertDropped(reset("target", "offset"), "bad_offset_target");
        assertDropped(reset("target", "timestamp", "timestamp", "yesterday"), "bad_range");
        assertDropped(reset("target", "shift"), "bad_range");
        assertDropped(reset("reason", ""), "bad_reason");
    }
}
