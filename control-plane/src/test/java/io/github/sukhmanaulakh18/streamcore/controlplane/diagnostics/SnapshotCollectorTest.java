package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ClusterInfo;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.GroupMember;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.GroupMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.PartitionMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RecordSink;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ScanResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;

class SnapshotCollectorTest {

    /** Time only moves when the collector "sleeps". */
    private static final class FakeTime extends Clock {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        final List<Duration> slept = new ArrayList<>();

        void sleep(Duration d) {
            slept.add(d);
            now = now.plus(d);
        }

        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    /** Every topic has one partition; partition ends grow by 10 and group "a" commits 5 more once time has passed. */
    private static final class FakeSession implements KafkaSession {
        final FakeTime time;
        final Instant start;
        List<String> topics = List.of("__consumer_offsets", "c", "b.dlq", "a", "marked");
        List<String> groups = List.of("z", "a", "m");
        boolean offline;
        boolean timeIndexFails;
        Instant askedSince;

        FakeSession(FakeTime time) {
            this.time = time;
            this.start = time.now;
        }

        private boolean later() {
            return time.now.isAfter(start);
        }

        @Override public ClusterInfo describeCluster(int timeoutMs) { return new ClusterInfo("kafka-id", 3, 2); }
        @Override public List<String> listTopicNames() { return topics; }

        @Override
        public List<TopicMetadata> describeTopics(Collection<String> names) {
            return names.stream().map(n -> new TopicMetadata(n, false, List.of(new PartitionMetadata(
                    0, offline ? null : 1, List.of(1), List.of(1), 2, later() ? 110 : 100)))).toList();
        }

        @Override public Map<String, String> topicConfigs(String topic) { throw new AssertionError("configs are not read"); }
        @Override public List<String> listConsumerGroupIds() { return groups; }

        @Override
        public Map<String, GroupMetadata> describeGroups(Collection<String> ids) {
            return ids.stream().collect(Collectors.toMap(id -> id, id -> new GroupMetadata(id, "STABLE",
                    List.of(new GroupMember("member-" + id, "client", "/10.0.0.1", List.of(new TopicPartition("a", 0)))))));
        }

        @Override
        public Map<String, Map<TopicPartition, Long>> committedOffsets(Collection<String> ids) {
            return ids.stream().collect(Collectors.toMap(id -> id,
                    id -> Map.of(new TopicPartition("a", 0), later() ? 55L : 50L)));
        }

        @Override
        public void alterCommittedOffsets(String groupId, Map<TopicPartition, Long> offsets) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<TopicPartition, Long> endOffsets(Collection<TopicPartition> partitions) {
            return partitions.stream().collect(Collectors.toMap(tp -> tp, tp -> later() ? 110L : 100L));
        }

        /** "b.dlq" got its last 6 records recently (ends at 110); nothing else did. */
        @Override
        public Map<TopicPartition, Long> offsetsForTime(Collection<TopicPartition> partitions, Instant since) {
            if (timeIndexFails) {
                throw new IllegalStateException("broker does not answer");
            }
            askedSince = since;
            return partitions.stream().collect(Collectors.toMap(tp -> tp, tp -> tp.topic().equals("b.dlq") ? 104L : -1L));
        }

        @Override
        public ScanResult scan(String t, int p, long from, long end, int max, RecordSink sink) {
            throw new AssertionError("records are never read");
        }

        @Override
        public ScanResult scan(String t, int p, long from, long end, int max, long deadlineMs, RecordSink sink) {
            throw new AssertionError("records are never read");
        }

        @Override public void close() {}
    }

    private final FakeTime time = new FakeTime();
    private final FakeSession session = new FakeSession(time);

    private DiagnosticSnapshot collect(int maxTopics, int maxGroups) throws InterruptedException {
        return new SnapshotCollector(Duration.ofSeconds(5), maxTopics, maxGroups, 1000, time, time::sleep)
                .collect(session, "id", Map.of("marked", true));
    }

    @Test
    void takesTwoSamplesOneWindowApart() throws InterruptedException {
        DiagnosticSnapshot s = collect(500, 200);
        assertThat(time.slept).containsExactly(Duration.ofSeconds(5));
        assertThat(s.windowMillis()).isEqualTo(5000);
        assertThat(s.secondAt()).isEqualTo(s.firstAt().plusSeconds(5));
        assertThat(s.cluster()).isEqualTo(new DiagnosticSnapshot.ClusterPart(3, 2));
        assertThat(s.topics()).extracting(DiagnosticSnapshot.TopicPart::name).containsExactly("a", "b.dlq", "c", "marked");
        assertThat(s.topics()).extracting(DiagnosticSnapshot.TopicPart::dlq).containsExactly(false, true, false, true);
        assertThat(s.topics().get(0).partitions()).containsExactly(
                new DiagnosticSnapshot.PartitionPart(0, 1, List.of(1), List.of(1), 2, 100, 110));
        assertThat(s.groups()).extracting(DiagnosticSnapshot.GroupPart::id).containsExactly("a", "m", "z");
        assertThat(s.groups().get(0).partitions()).containsExactly(
                new DiagnosticSnapshot.GroupPartition("a", 0, 50L, 55L, 100L, 110L, "member-a"));
        assertThat(s.limits()).isEqualTo(new DiagnosticSnapshot.Limits(500, 200, false, false));
    }

    @Test
    void deadLetterQueuesCountTheirRecentRecordsFromTheTimeIndex() throws InterruptedException {
        DiagnosticSnapshot s = collect(500, 200);
        assertThat(session.askedSince).isEqualTo(s.secondAt().minus(Duration.ofMinutes(5)));
        assertThat(s.topics()).extracting(DiagnosticSnapshot.TopicPart::recent).containsExactly(
                null, new DiagnosticSnapshot.Recent(300, 6), null, new DiagnosticSnapshot.Recent(300, 0));
    }

    @Test
    void aTimeIndexThatDoesNotAnswerLeavesTheCountUnknown() throws InterruptedException {
        session.timeIndexFails = true;
        DiagnosticSnapshot s = collect(500, 200);
        assertThat(s.topics()).extracting(DiagnosticSnapshot.TopicPart::recent).containsOnlyNulls();
        assertThat(s.topics()).extracting(DiagnosticSnapshot.TopicPart::dlq).containsExactly(false, true, false, true);
    }

    @Test
    void capsTakeTheFirstNamesAndSaySo() throws InterruptedException {
        DiagnosticSnapshot s = collect(2, 1);
        assertThat(s.topics()).extracting(DiagnosticSnapshot.TopicPart::name).containsExactly("a", "b.dlq");
        assertThat(s.groups()).extracting(DiagnosticSnapshot.GroupPart::id).containsExactly("a");
        assertThat(s.limits()).isEqualTo(new DiagnosticSnapshot.Limits(2, 1, true, true));
    }

    @Test
    void anOfflinePartitionHasNoEndOffset() throws InterruptedException {
        session.offline = true;
        DiagnosticSnapshot s = collect(500, 200);
        assertThat(s.topics().get(0).partitions().get(0).endOffset2()).isEqualTo(-1);
        assertThat(s.groups().get(0).partitions().get(0).endOffset2()).isNull();
    }

    @Test
    void endOffsetsOfTopicsBeyondTheCapAreStillRead() throws InterruptedException {
        session.topics = List.of("0", "a");
        DiagnosticSnapshot s = collect(1, 200);
        assertThat(s.groups().get(0).partitions().get(0).endOffset2()).isEqualTo(110);
    }
}
