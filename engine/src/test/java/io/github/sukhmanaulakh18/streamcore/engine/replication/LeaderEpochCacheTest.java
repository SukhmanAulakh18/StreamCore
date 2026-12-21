package io.github.sukhmanaulakh18.streamcore.engine.replication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import io.github.sukhmanaulakh18.streamcore.engine.replication.LeaderEpochCache.EpochEnd;
import io.github.sukhmanaulakh18.streamcore.engine.replication.LeaderEpochCache.EpochEntry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LeaderEpochCacheTest {

    @TempDir
    Path dir;

    private LeaderEpochCache sample() throws IOException {
        LeaderEpochCache c = LeaderEpochCache.open(dir);
        c.assign(0, 0);
        c.assign(1, 10);
        c.assign(3, 20);
        return c;
    }

    @Test
    void emptyCacheHasNoEpoch() throws IOException {
        LeaderEpochCache c = LeaderEpochCache.open(dir);
        assertThat(c.latestEpoch()).isEqualTo(-1);
        assertThat(c.endOffsetFor(0, 5)).isEqualTo(LeaderEpochCache.UNDEFINED);
    }

    @Test
    void assignIgnoresStaleEpochsAndRejectsRegressingOffsets() throws IOException {
        LeaderEpochCache c = sample();
        assertThat(c.assign(3, 25)).isFalse();
        assertThat(c.assign(2, 25)).isFalse();
        assertThat(c.entries()).hasSize(3);
        assertThatThrownBy(() -> c.assign(4, 19)).isInstanceOf(IllegalArgumentException.class);
        assertThat(c.assign(4, 20)).isTrue(); // same start offset is allowed (empty epoch)
        assertThat(c.latestEpoch()).isEqualTo(4);
    }

    @Test
    void kip101EndOffsets() throws IOException {
        LeaderEpochCache c = sample();
        assertThat(c.endOffsetFor(0, 30)).isEqualTo(new EpochEnd(0, 10));
        assertThat(c.endOffsetFor(1, 30)).isEqualTo(new EpochEnd(1, 20));
        // follower's last epoch 2 never existed on this leader: answer is the end of epoch 1
        assertThat(c.endOffsetFor(2, 30)).isEqualTo(new EpochEnd(1, 20));
        assertThat(c.endOffsetFor(3, 30)).isEqualTo(new EpochEnd(3, 30));
        assertThat(c.endOffsetFor(9, 30)).isEqualTo(new EpochEnd(3, 30));
    }

    @Test
    void epochBelowFirstEntryIsUndefined() throws IOException {
        LeaderEpochCache c = LeaderEpochCache.open(dir);
        c.assign(5, 100);
        assertThat(c.endOffsetFor(4, 200)).isEqualTo(LeaderEpochCache.UNDEFINED);
        assertThat(c.endOffsetFor(5, 200)).isEqualTo(new EpochEnd(5, 200));
    }

    @Test
    void truncateFromEndDropsEntriesStartingAtOrAfterOffset() throws IOException {
        LeaderEpochCache c = sample();
        c.truncateFromEnd(20);
        assertThat(c.entries()).containsExactly(new EpochEntry(0, 0), new EpochEntry(1, 10));
        c.truncateFromEnd(15);
        assertThat(c.entries()).containsExactly(new EpochEntry(0, 0), new EpochEntry(1, 10));
        c.truncateFromEnd(10);
        assertThat(c.entries()).containsExactly(new EpochEntry(0, 0));
    }

    @Test
    void truncateFromStartClampsFirstEntry() throws IOException {
        LeaderEpochCache c = sample();
        c.truncateFromStart(12);
        assertThat(c.entries()).containsExactly(new EpochEntry(1, 12), new EpochEntry(3, 20));
        c.truncateFromStart(20);
        assertThat(c.entries()).containsExactly(new EpochEntry(3, 20));
    }

    @Test
    void persistsAcrossReopen() throws IOException {
        sample();
        LeaderEpochCache again = LeaderEpochCache.open(dir);
        assertThat(again.entries()).containsExactly(new EpochEntry(0, 0), new EpochEntry(1, 10), new EpochEntry(3, 20));
        again.truncateFromEnd(20);
        assertThat(LeaderEpochCache.open(dir).latestEpoch()).isEqualTo(1);
        assertThat(Files.exists(dir.resolve("leader-epoch-checkpoint.tmp"))).isFalse();
    }

    @Test
    void corruptFileIsAnExplicitErrorNotAReset() throws IOException {
        sample();
        Path f = dir.resolve(LeaderEpochCache.FILE_NAME);
        byte[] b = Files.readAllBytes(f);
        b[b.length - 6] ^= 0x01; // flip a payload bit
        Files.write(f, b);
        assertThatThrownBy(() -> LeaderEpochCache.open(dir)).isInstanceOf(CorruptCheckpointException.class)
                .hasMessageContaining("CRC32C");
        Files.write(f, new byte[] {1, 2, 3});
        assertThatThrownBy(() -> LeaderEpochCache.open(dir)).isInstanceOf(CorruptCheckpointException.class);
        // truncated file
        byte[] full = b.clone();
        full[b.length - 6] ^= 0x01;
        Files.write(f, java.util.Arrays.copyOf(full, full.length - 3));
        assertThatThrownBy(() -> LeaderEpochCache.open(dir)).isInstanceOf(CorruptCheckpointException.class);
    }

    @Test
    void highWatermarkCheckpointRoundTripsAndDetectsCorruption() throws IOException {
        HighWatermarkCheckpoint cp = new HighWatermarkCheckpoint(dir);
        assertThat(cp.read()).isEmpty();
        Map<TopicPartition, Long> hw = Map.of(new TopicPartition("orders", 0), 42L,
                new TopicPartition("orders", 1), 0L, new TopicPartition("ünï", 3), 9_000_000_000L);
        cp.write(hw);
        assertThat(new HighWatermarkCheckpoint(dir).read()).isEqualTo(hw);
        cp.write(Map.of());
        assertThat(cp.read()).isEmpty();
        cp.write(hw);
        Path f = dir.resolve(HighWatermarkCheckpoint.FILE_NAME);
        byte[] b = Files.readAllBytes(f);
        b[14] ^= 0x40;
        Files.write(f, b);
        assertThatThrownBy(cp::read).isInstanceOf(CorruptCheckpointException.class);
    }
}
