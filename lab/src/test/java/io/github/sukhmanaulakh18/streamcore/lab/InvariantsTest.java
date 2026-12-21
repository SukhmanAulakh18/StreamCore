package io.github.sukhmanaulakh18.streamcore.lab;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class InvariantsTest {
    private static final String EXP = "duplicate";
    private long id;

    private Effect effect(String key, long seq, int partition, long offset, long produced, long processed) {
        return new Effect(++id, key, seq, EventGenerator.expectedChecksum(EXP, key, seq), partition, offset, produced,
                processed);
    }

    private List<Effect> full(String key, int n) {
        List<Effect> l = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            l.add(effect(key, i, 0, i, 1000, 1010));
        }
        return l;
    }

    @Test
    void noLossPassesWhenEveryEventHasAnEffect() {
        InvariantResult r = Invariants.noLoss(EXP, Map.of("a", 5L), full("a", 5));
        assertThat(r.passed()).isTrue();
        assertThat(r.evidence()).containsEntry("missingEvents", 0L);
    }

    @Test
    void noLossFailsAndNamesTheMissingEvents() {
        List<Effect> effects = full("a", 5);
        effects.remove(3);
        InvariantResult r = Invariants.noLoss(EXP, Map.of("a", 5L), effects);
        assertThat(r.passed()).isFalse();
        assertThat(r.evidence()).containsEntry("missingEvents", 1L).containsEntry("missingExamples", List.of("a#3"));
    }

    @Test
    void anEffectWithTheWrongChecksumDoesNotCountAsPresent() {
        List<Effect> effects = full("a", 2);
        effects.set(1, new Effect(99, "a", 1, "00000000", 0, 1, 1, 2));
        assertThat(Invariants.noLoss(EXP, Map.of("a", 2L), effects).passed()).isFalse();
    }

    @Test
    void noDuplicatesDetectsASecondRowForTheSameKeyAndSequence() {
        List<Effect> effects = full("a", 3);
        assertThat(Invariants.noDuplicates(effects).passed()).isTrue();
        effects.add(effect("a", 1, 0, 1, 1000, 1020));
        InvariantResult r = Invariants.noDuplicates(effects);
        assertThat(r.passed()).isFalse();
        assertThat(r.evidence()).containsEntry("extraRows", 1L).containsEntry("duplicateExamples", List.of("a#1 x2"));
    }

    @Test
    void perKeyOrderChecksOffsetsPerKeyAndPartition() {
        List<Effect> ok = new ArrayList<>(List.of(effect("a", 0, 0, 5, 1, 2), effect("a", 1, 1, 3, 1, 2),
                effect("a", 2, 0, 9, 1, 2), effect("a", 3, 1, 4, 1, 2)));
        assertThat(Invariants.perKeyOrder(ok).passed()).isTrue();

        List<Effect> bad = new ArrayList<>(List.of(effect("a", 0, 0, 5, 1, 2), effect("a", 2, 0, 9, 1, 2),
                effect("a", 1, 0, 7, 1, 2)));
        InvariantResult r = Invariants.perKeyOrder(bad);
        assertThat(r.passed()).isFalse();
        assertThat(r.evidence()).containsEntry("orderViolations", 1L);
    }

    @Test
    void crossPartitionSequenceInversionsAreMeasuredButNotAViolation() {
        // seq 1 (partition 1) applied before seq 0 (partition 0): Kafka makes no promise across partitions
        List<Effect> l = List.of(effect("a", 1, 1, 0, 1, 2), effect("a", 0, 0, 0, 1, 2));
        InvariantResult r = Invariants.perKeyOrder(l);
        assertThat(r.passed()).isTrue();
        assertThat(r.evidence()).containsEntry("seqInversionsAnyPartition", 1L);
    }

    @Test
    void invalidToDlqNeedsEveryInvalidKeyInTheDlqAndNoEffectForThem() {
        Set<String> invalid = Set.of("bad-1", "bad-2");
        assertThat(Invariants.invalidToDlq(invalid, Set.of("bad-1", "bad-2"), List.of()).passed()).isTrue();
        InvariantResult missing = Invariants.invalidToDlq(invalid, Set.of("bad-1"), List.of());
        assertThat(missing.passed()).isFalse();
        assertThat(missing.evidence()).containsEntry("missingExamples", List.of("bad-2"));
        List<Effect> leaked = List.of(new Effect(1, "bad-1", 0, "x", 0, 0, 1, 2));
        assertThat(Invariants.invalidToDlq(invalid, Set.of("bad-1", "bad-2"), leaked).passed()).isFalse();
    }

    @Test
    void boundedLatencyUsesTheP99AndFailsForEventsNeverProcessed() {
        List<Effect> fast = full("a", 100);
        assertThat(Invariants.boundedLatency(Map.of("a", 100L), fast, 1000).passed()).isTrue();
        assertThat(Invariants.boundedLatency(Map.of("a", 100L), fast, 5).passed()).isFalse();
        assertThat(Invariants.boundedLatency(Map.of("a", 101L), fast, 1000).passed()).isFalse();
    }

    @Test
    void lagRecoversNeedsAMeasuredRecoveryWithinTheThreshold() {
        assertThat(Invariants.lagRecovers(500L, 1000, 0).passed()).isTrue();
        assertThat(Invariants.lagRecovers(1500L, 1000, 0).passed()).isFalse();
        assertThat(Invariants.lagRecovers(null, 1000, 40).passed()).isFalse();
    }

    @Test
    void boundedMemoryComparesTheMaximumToTheLimit() {
        assertThat(Invariants.boundedMemory(600, 1000, 0, 10).passed()).isTrue();
        assertThat(Invariants.boundedMemory(1001, 1000, 0, 10).passed()).isFalse();
    }

    @Test
    void progressAfterOutageNeedsAnEffectSoonAfterTheOutageEnds() {
        List<Effect> l = List.of(effect("a", 0, 0, 0, 1, 900), effect("a", 1, 0, 1, 1, 1500));
        assertThat(Invariants.progressAfterOutage(l, 1000, 1000).passed()).isTrue();
        assertThat(Invariants.progressAfterOutage(l, 1000, 100).passed()).isFalse();
        assertThat(Invariants.progressAfterOutage(l, 2000, 1000).passed()).isFalse();
    }

    @Test
    void invariantsWithNothingToJudgeFailInsteadOfPassingVacuously() {
        List<InvariantResult> vacuous = List.of(
                Invariants.noLoss(EXP, Map.of(), List.of()),
                Invariants.noDuplicates(List.of()),
                Invariants.perKeyOrder(List.of()),
                Invariants.invalidToDlq(Set.of(), Set.of(), List.of()),
                Invariants.boundedMemory(0, 1000, 0, 0));
        for (InvariantResult r : vacuous) {
            assertThat(r.passed()).as(r.invariant()).isFalse();
            assertThat(r.evidence()).containsEntry("reason", "nothing to judge");
        }
    }

    @Test
    void aPassThatWasCutShortByALimitIsReportedAsInconclusiveFailure() {
        InvariantResult pass = new InvariantResult("no_loss", true, Map.of("expectedEvents", 5L));
        InvariantResult r = Invariants.inconclusive(pass, "max_duration");
        assertThat(r.passed()).isFalse();
        assertThat(r.evidence()).containsEntry("inconclusive", true).containsEntry("expectedEvents", 5L);
        assertThat(r.evidence().get("reason").toString()).contains("max_duration");
        InvariantResult fail = new InvariantResult("no_loss", false, Map.of("missingEvents", 1L));
        assertThat(Invariants.inconclusive(fail, "max_duration")).isSameAs(fail);
    }
}
