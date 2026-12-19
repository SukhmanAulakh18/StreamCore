package io.github.sukhmanaulakh18.streamcore.engine.broker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.engine.log.CorruptLogException;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BrokerTest {
    @TempDir
    Path dir;

    private static BrokerConfig config() {
        LogConfig lc = LogConfig.defaults().withMaxRecordBytes(512).withSegmentBytes(1024).withIndexIntervalBytes(128);
        return BrokerConfig.defaults().withLogConfig(lc);
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String s(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    @Test
    void createTopicLaysOutDirectories() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("orders", 3);
            assertThat(broker.topics()).containsExactly("orders");
            assertThat(broker.partitionCount("orders")).isEqualTo(3);
        }
        Path t = dir.resolve("topics/orders");
        assertThat(t.resolve("topic.properties")).exists();
        for (int i = 0; i < 3; i++) assertThat(t.resolve("p-" + i)).isDirectory();
    }

    @Test
    void offsetsArePartitionLocal() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", 2);
            assertThat(broker.produce("t", 0, null, b("a")).offset()).isZero();
            assertThat(broker.produce("t", 1, null, b("b")).offset()).isZero();
            assertThat(broker.produce("t", 0, null, b("c")).offset()).isEqualTo(1);
            assertThat(broker.endOffset(new TopicPartition("t", 0))).isEqualTo(2);
            assertThat(broker.endOffset(new TopicPartition("t", 1))).isEqualTo(1);
            assertThat(broker.startOffset(new TopicPartition("t", 1))).isZero();
        }
    }

    @Test
    void keyedProduceIsStableAndOrdered() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", 4);
            Set<Integer> parts = new HashSet<>();
            for (int i = 0; i < 100; i++) parts.add(broker.produce("t", -1, b("k"), b("v" + i)).partition());
            assertThat(parts).hasSize(1);
            int p = parts.iterator().next();
            assertThat(p).isEqualTo(Partitioner.forKey(b("k"), 4));
            List<Record> all = new ArrayList<>();
            long next = 0;
            while (next < 100) {
                List<Record> got = broker.fetch("t", p, next, 4096);
                assertThat(got).isNotEmpty();
                all.addAll(got);
                next = got.get(got.size() - 1).offset() + 1;
            }
            assertThat(all).hasSize(100);
            for (int i = 0; i < 100; i++) assertThat(s(all.get(i).value())).isEqualTo("v" + i);
        }
    }

    @Test
    void nullKeysRoundRobin() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", 3);
            for (int i = 0; i < 6; i++) {
                assertThat(broker.produce("t", -1, null, b("x")).partition()).isEqualTo(i % 3);
            }
        }
    }

    @Test
    void produceBatchKeepsOrder() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", 2);
            broker.produce("t", 1, null, b("first"));
            long first = broker.produceBatch("t", 1, List.of(
                    Log.Entry.of(null, b("a")), Log.Entry.of(null, b("b")), Log.Entry.of(null, b("c"))));
            assertThat(first).isEqualTo(1);
            List<Record> got = broker.fetch("t", 1, 1, 4096);
            assertThat(got).extracting(r -> s(r.value())).containsExactly("a", "b", "c");
        }
    }

    @Test
    void reopenPreservesEverything() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("a", 2);
            broker.createTopic("b", 1);
            for (int i = 0; i < 5; i++) broker.produce("a", i % 2, null, b("v" + i));
        }
        try (Broker broker = Broker.open(dir, config())) {
            assertThat(broker.topics()).containsExactly("a", "b");
            assertThat(broker.partitionCount("a")).isEqualTo(2);
            assertThat(broker.partitionCount("b")).isEqualTo(1);
            assertThat(broker.fetch("a", 0, 0, 4096)).extracting(r -> s(r.value())).containsExactly("v0", "v2", "v4");
            assertThat(broker.fetch("a", 1, 0, 4096)).extracting(r -> s(r.value())).containsExactly("v1", "v3");
            assertThat(broker.produce("a", 0, null, b("n")).offset()).isEqualTo(3);
        }
    }

    @Test
    void errors() throws IOException {
        BrokerConfig cfg = config();
        Broker broker = Broker.open(dir, cfg);
        broker.createTopic("t", 3);
        assertThatThrownBy(() -> broker.createTopic("t", 3)).isInstanceOf(TopicExistsException.class);
        assertThatThrownBy(() -> broker.createTopic("x", 0)).isInstanceOf(InvalidPartitionException.class);
        assertThatThrownBy(() -> broker.createTopic("x", cfg.maxPartitionsPerTopic() + 1))
                .isInstanceOf(InvalidPartitionException.class);
        assertThatThrownBy(() -> broker.produce("nope", 0, null, b("v"))).isInstanceOf(UnknownTopicException.class);
        assertThatThrownBy(() -> broker.fetch("nope", 0, 0, 100)).isInstanceOf(UnknownTopicException.class);
        assertThatThrownBy(() -> broker.produce("t", 3, null, b("v"))).isInstanceOf(InvalidPartitionException.class);
        assertThatThrownBy(() -> broker.produce("t", -2, null, b("v"))).isInstanceOf(InvalidPartitionException.class);
        assertThatThrownBy(() -> broker.fetch("t", 3, 0, 100)).isInstanceOf(InvalidPartitionException.class);
        assertThatThrownBy(() -> broker.createTopic("bad/name", 1)).isInstanceOf(InvalidNameException.class);
        broker.close();
        broker.close();
        assertThatThrownBy(() -> broker.produce("t", 0, null, b("v")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("broker is closed");
        assertThatThrownBy(broker::topics).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> broker.createTopic("y", 1)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void incompleteCreationIsIgnoredAndReplaced() throws IOException {
        Files.createDirectories(dir.resolve("topics/ghost/p-0"));
        try (Broker broker = Broker.open(dir, config())) {
            assertThat(broker.topics()).isEmpty();
            broker.createTopic("ghost", 2);
            assertThat(broker.produce("ghost", 1, null, b("v")).offset()).isZero();
        }
        assertThat(dir.resolve("topics/ghost/topic.properties")).exists();
    }

    @Test
    void corruptMetadataFailsOpen() throws IOException {
        Path t = dir.resolve("topics/bad");
        Files.createDirectories(t.resolve("p-0"));
        Files.writeString(t.resolve("topic.properties"), "format.version=1\npartitions=abc\n");
        assertThatThrownBy(() -> Broker.open(dir, config()))
                .isInstanceOf(CorruptLogException.class)
                .hasMessageContaining("bad");

        Files.writeString(t.resolve("topic.properties"), "format.version=1\npartitions=2\n");
        assertThatThrownBy(() -> Broker.open(dir, config()))
                .isInstanceOf(CorruptLogException.class)
                .hasMessageContaining("bad");

        Files.writeString(t.resolve("topic.properties"), "format.version=9\npartitions=1\n");
        assertThatThrownBy(() -> Broker.open(dir, config())).isInstanceOf(CorruptLogException.class);
    }
}
