package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.engine.cluster.HistoryChecker.Ack;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.HistoryChecker.History;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.HistoryChecker.HwSample;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.HistoryChecker.Obs;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.HistoryChecker.Rec;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.HistoryChecker.ReplicaLog;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.HistoryChecker.Result;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The checker must catch each violation it claims to catch, and stay quiet on a clean history. */
class HistoryCheckerTest {
    private static List<Rec> log(String... values) {
        List<Rec> out = new ArrayList<>();
        for (int i = 0; i < values.length; i++) out.add(new Rec(i, 1000 + i, "k", values[i]));
        return out;
    }

    private static History history(List<Ack> acks, List<Obs> obs, List<HwSample> hw, List<Rec> leader, List<Rec> other) {
        return new History(acks, obs, hw, List.of(new ReplicaLog(0, leader), new ReplicaLog(1, other)), 0, leader.size());
    }

    private static Ack ack(int p, long seq, short acks, long offset) {
        return new Ack(p, seq, acks, offset, 0);
    }

    @Test
    void cleanHistoryPasses() {
        List<Rec> l = log("p0-0", "p0-1", "p1-0");
        Result r = HistoryChecker.check(history(
                List.of(ack(0, 0, HistoryChecker.ACKS_ALL, 0), ack(0, 1, HistoryChecker.ACKS_ALL, 1), ack(1, 0, HistoryChecker.ACKS_ONE, 2)),
                List.of(new Obs(0, 1, "p0-1", 3, 5)),
                List.of(new HwSample(0, 1, 1, 1, 1), new HwSample(0, 1, 1, 3, 2)),
                l, l));
        assertThat(r.violations()).isEmpty();
        assertThat(r.stats().ackedAll()).isEqualTo(2);
        assertThat(r.stats().ackedOne()).isEqualTo(1);
    }

    @Test
    void lostAcknowledgedWriteIsAViolationButLostAcksOneIsOnlyCounted() {
        List<Rec> l = log("p0-0");
        Result r = HistoryChecker.check(history(
                List.of(ack(0, 1, HistoryChecker.ACKS_ALL, 1), ack(1, 0, HistoryChecker.ACKS_ONE, 5)), List.of(), List.of(), l, l));
        assertThat(r.violations()).hasSize(1);
        assertThat(r.violations().getFirst()).contains("LOST").contains("p0-1");
        assertThat(r.stats().lostAckedOne()).isEqualTo(1);
    }

    @Test
    void divergentReplicaIsAViolation() {
        Result r = HistoryChecker.check(history(List.of(), List.of(), List.of(), log("a", "b"), log("a", "x")));
        assertThat(r.violations()).anyMatch(s -> s.contains("differs"));
    }

    @Test
    void shortReplicaIsAViolation() {
        Result r = HistoryChecker.check(history(List.of(), List.of(), List.of(), log("a", "b"), log("a")));
        assertThat(r.violations()).anyMatch(s -> s.contains("has 1 records"));
    }

    @Test
    void offsetGapIsAViolation() {
        List<Rec> gap = List.of(new Rec(0, 1, "k", "a"), new Rec(2, 1, "k", "b"));
        Result r = HistoryChecker.check(history(List.of(), List.of(), List.of(), gap, gap));
        assertThat(r.violations()).anyMatch(s -> s.contains("not contiguous"));
    }

    @Test
    void consumerSeeingAVanishedRecordOrBeyondTheHwIsAViolation() {
        List<Rec> l = log("p0-0", "p0-1");
        Result vanished = HistoryChecker.check(history(List.of(), List.of(new Obs(0, 1, "p0-9", 2, 0)), List.of(), l, l));
        assertThat(vanished.violations()).anyMatch(s -> s.contains("not in the final committed log"));
        Result beyond = HistoryChecker.check(history(List.of(), List.of(new Obs(0, 1, "p0-1", 1, 0)), List.of(), l, l));
        assertThat(beyond.violations()).anyMatch(s -> s.contains("at or above the HW"));
    }

    @Test
    void perProducerOrderOfAcknowledgedRecordsIsChecked() {
        List<Rec> l = log("p0-1", "p0-0");
        Result r = HistoryChecker.check(history(
                List.of(ack(0, 0, HistoryChecker.ACKS_ALL, 1), ack(0, 1, HistoryChecker.ACKS_ALL, 0)), List.of(), List.of(), l, l));
        assertThat(r.violations()).anyMatch(s -> s.contains("order broken"));
    }

    @Test
    void hwDecreaseInOneEpochIsAViolationButNotAcrossRestartsOrEpochs() {
        List<Rec> l = log("a", "b", "c");
        Result same = HistoryChecker.check(history(List.of(), List.of(),
                List.of(new HwSample(0, 2, 1, 3, 1), new HwSample(0, 2, 1, 2, 2)), l, l));
        assertThat(same.violations()).anyMatch(s -> s.contains("HW decreased"));
        Result restart = HistoryChecker.check(history(List.of(), List.of(),
                List.of(new HwSample(0, 2, 1, 3, 1), new HwSample(0, 2, 2, 2, 2), new HwSample(0, 3, 3, 1, 3)), l, l));
        assertThat(restart.violations()).isEmpty();
        assertThat(restart.stats().hwRegressionsAcrossRestart()).isEqualTo(1);
    }

    @Test
    void sampledHwAboveTheFinalHwMeansCommittedDataVanished() {
        List<Rec> l = log("a");
        Result r = HistoryChecker.check(history(List.of(), List.of(), List.of(new HwSample(0, 1, 1, 2, 1)), l, l));
        assertThat(r.violations()).anyMatch(s -> s.contains("vanished"));
    }

    @Test
    void duplicatesAreCountedNotAsserted() {
        List<Rec> l = log("p0-0", "p0-1", "p0-1", "p0-0");
        Result r = HistoryChecker.check(history(
                List.of(ack(0, 0, HistoryChecker.ACKS_ALL, 0), ack(0, 1, HistoryChecker.ACKS_ALL, 2)), List.of(), List.of(), l, l));
        assertThat(r.violations()).isEmpty();
        assertThat(r.stats().duplicates()).isEqualTo(2);
        assertThat(r.stats().outOfOrderDuplicates()).isEqualTo(1);
    }
}
