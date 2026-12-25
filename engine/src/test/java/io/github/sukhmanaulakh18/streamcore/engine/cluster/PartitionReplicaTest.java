package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ReplicaFetchRequest;
import io.github.sukhmanaulakh18.streamcore.engine.replication.LeaderEpochCache;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PartitionReplicaTest {

    @TempDir
    Path dir;

    @Test
    void theReasonForAFailStopIsReportedUntilTheReplicaIsRestarted() throws IOException {
        try (Log log = Log.open(dir, LogConfig.defaults())) {
            PartitionReplica r = new PartitionReplica(new TopicPartition("t", 0), 1, 2, log, LeaderEpochCache.open(dir), 0);
            r.becomeFollower(0, 1, List.of(0, 1), List.of(0, 1, 2));
            assertThat(r.failureReason()).isNull();

            r.markFailed("java.lang.IllegalStateException: boom");

            assertThat(r.failed()).isTrue();
            assertThat(r.failureReason()).isEqualTo("java.lang.IllegalStateException: boom");

            r.becomeFollower(0, 2, List.of(0, 1), List.of(0, 1, 2));
            assertThat(r.failureReason()).isNull();
        }
    }

    /**
     * A leader asks to add a follower to the ISR. Until it hears the answer, the controller may already count the
     * follower as a member and elect it, so nothing it does not have yet may become committed. Otherwise it wins
     * an election without committed records and the old leader has to truncate below its high watermark.
     */
    @Test
    void theHighWatermarkWaitsForAFollowerThatIsBeingAddedToTheIsr() throws IOException {
        try (Log log = Log.open(dir, LogConfig.defaults())) {
            PartitionReplica r = new PartitionReplica(new TopicPartition("t", 0), 1, 2, log, LeaderEpochCache.open(dir), 0);
            r.becomeLeader(0, List.of(1), List.of(0, 1, 2), 0);
            log.append(bytes("k"), bytes("a"));
            r.refresh();
            r.fetch(new ReplicaFetchRequest(0, "t", 0, 1, 0, 0, 1000), 0, 1000, 1);
            assertThat(r.proposeIsrChange(2, 1_000).isr()).containsExactlyInAnyOrder(1, 0);

            log.append(bytes("k"), bytes("b")); // the answer is still on its way
            r.refresh();

            assertThat(r.highWatermark()).isEqualTo(1);
        }
    }

    /** The same when the answer never comes: the change may be committed all the same. */
    @Test
    void anUnansweredIsrChangeKeepsTheHighWatermarkBackUntilALaterOneIsAnswered() throws IOException {
        try (Log log = Log.open(dir, LogConfig.defaults())) {
            PartitionReplica r = new PartitionReplica(new TopicPartition("t", 0), 1, 2, log, LeaderEpochCache.open(dir), 0);
            r.becomeLeader(0, List.of(1), List.of(0, 1, 2), 0);
            r.fetch(new ReplicaFetchRequest(0, "t", 0, 0, -1, 0, 1000), 0, 1000, 1);
            r.isrChangeDone(r.proposeIsrChange(2, 1_000), null);
            log.append(bytes("k"), bytes("a"));
            r.refresh();
            assertThat(r.highWatermark()).isZero();

            // Node 0 stops fetching: the leader proposes itself alone again, and the answer releases the HW.
            PartitionReplica.IsrProposal again = r.proposeIsrChange(10_000, 1_000);
            assertThat(again.isr()).containsExactly(1);
            r.isrChangeDone(again, true);
            assertThat(r.highWatermark()).isEqualTo(1);
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
