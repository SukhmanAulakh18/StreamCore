package io.github.sukhmanaulakh18.streamcore.engine.broker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Teaching test: the ORDER of "process" and "commit" decides what a crash costs you.
 *
 * <p>A consumer's committed offset is its only memory across a restart. If it crashes while handling
 * record 4, the restart resumes from whatever was committed. Two orders are possible:
 * <ul>
 *   <li>commit first, then process: a crash in between loses the record (at-most-once);
 *   <li>process first, then commit: a crash in between repeats the record (at-least-once).
 * </ul>
 * Neither is exactly-once. Exactly-once effects would need idempotent processing or a transaction that covers
 * both the output and the offset commit, which this engine does not provide.
 */
class DeliverySemanticsTest {
    private static final TopicPartition TP = new TopicPartition("t", 0);
    private static final int CRASH_AT = 4; // the fifth record (offsets are 0-based)

    @TempDir
    Path dir;

    private final List<String> sideEffects = new ArrayList<>();

    private static BrokerConfig config() {
        LogConfig lc = LogConfig.defaults().withMaxRecordBytes(512).withSegmentBytes(1024).withIndexIntervalBytes(128);
        return BrokerConfig.defaults().withLogConfig(lc);
    }

    private Broker brokerWithTenRecords() throws IOException {
        Broker broker = Broker.open(dir, config());
        broker.createTopic("t", 1);
        for (int i = 0; i < 10; i++) broker.produce("t", 0, null, ("v" + i).getBytes(StandardCharsets.UTF_8));
        return broker;
    }

    /** The "external system": a visible side effect that cannot be undone. */
    private void process(Record r) {
        sideEffects.add(new String(r.value(), StandardCharsets.UTF_8));
    }

    /**
     * One consumer run from the committed offset to the end. If {@code crashAtOffset} is a valid offset, the
     * run dies with an exception at that record, either before or after processing it.
     */
    private void run(Broker broker, boolean commitFirst, long crashAtOffset) throws IOException {
        long next = broker.committedOffset("g", TP).orElse(0);
        while (next < broker.endOffset(TP)) {
            Record r = broker.fetch("t", 0, next, 1024).get(0);
            if (commitFirst) {
                broker.commitOffsets("g", Map.of(TP, r.offset() + 1)); // "I have taken this one"
                if (r.offset() == crashAtOffset) {
                    // crash after the commit but before processing: the record is gone for good
                    throw new IllegalStateException("crash before processing " + r.offset());
                }
                process(r);
            } else {
                process(r);
                if (r.offset() == crashAtOffset) {
                    // crash after processing but before the commit: the work is done but not recorded
                    throw new IllegalStateException("crash after processing " + r.offset());
                }
                broker.commitOffsets("g", Map.of(TP, r.offset() + 1));
            }
            next = r.offset() + 1;
        }
    }

    @Test
    void atMostOnceCommitBeforeProcessLosesTheCrashedRecord() throws IOException {
        try (Broker broker = brokerWithTenRecords()) {
            assertThatThrownBy(() -> run(broker, true, CRASH_AT)).isInstanceOf(IllegalStateException.class);
            // restart: resumes from committed offset 5, so v4 is skipped forever
            run(broker, true, -1);
            assertThat(sideEffects).hasSize(9);
            assertThat(new HashSet<>(sideEffects)).hasSize(9);
            assertThat(sideEffects).doesNotContain("v4");
            assertThat(sideEffects).contains("v0", "v3", "v5", "v9");
        }
    }

    @Test
    void atLeastOnceCommitAfterProcessRepeatsTheCrashedRecord() throws IOException {
        try (Broker broker = brokerWithTenRecords()) {
            assertThatThrownBy(() -> run(broker, false, CRASH_AT)).isInstanceOf(IllegalStateException.class);
            // restart: committed offset is still 4, so v4 is handled a second time
            run(broker, false, -1);
            assertThat(sideEffects).hasSize(11);
            assertThat(new HashSet<>(sideEffects)).hasSize(10);
            assertThat(sideEffects.stream().filter("v4"::equals).count()).isEqualTo(2);
            assertThat(sideEffects.stream().filter(v -> !v.equals("v4")).distinct().count()).isEqualTo(9);
        }
    }
}
