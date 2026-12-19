package io.github.sukhmanaulakh18.streamcore.engine.broker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.jupiter.api.Test;

class PartitionerTest {
    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void sameKeySamePartition() {
        int first = Partitioner.forKey(b("user-42"), 7);
        for (int i = 0; i < 10; i++) assertThat(Partitioner.forKey(b("user-42"), 7)).isEqualTo(first);
        new Partitioner().nextRoundRobin(3);
        assertThat(Partitioner.forKey(b("user-42"), 7)).isEqualTo(first);
    }

    @Test
    void alwaysInRange() {
        Random rnd = new Random(1);
        for (int n = 1; n <= 17; n++) {
            for (int i = 0; i < 1000; i++) {
                byte[] k = new byte[rnd.nextInt(32)];
                rnd.nextBytes(k);
                assertThat(Partitioner.forKey(k, n)).isBetween(0, n - 1);
            }
        }
    }

    @Test
    void spreadsKeys() {
        int[] counts = new int[4];
        for (int i = 0; i < 1000; i++) counts[Partitioner.forKey(b("key-" + i), 4)]++;
        for (int c : counts) assertThat(c).isGreaterThanOrEqualTo(150);
    }

    @Test
    void roundRobin() {
        Partitioner p = new Partitioner();
        int[] got = new int[6];
        for (int i = 0; i < 6; i++) got[i] = p.nextRoundRobin(3);
        assertThat(got).containsExactly(0, 1, 2, 0, 1, 2);
    }

    @Test
    void rejectsBadArguments() {
        assertThatThrownBy(() -> Partitioner.forKey(null, 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Partitioner.forKey(b("k"), 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
