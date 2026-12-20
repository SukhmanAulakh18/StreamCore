package io.github.sukhmanaulakh18.streamcore.lab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.labsample.OrderEvent;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EventGeneratorTest {

    private static List<Planned> all(EventGenerator g) {
        List<Planned> l = new ArrayList<>();
        g.forEachRemaining(l::add);
        return l;
    }

    private static EventGenerator gen(long seed, EventGenerator.Faults f) {
        return new EventGenerator("duplicate", "", 10, 3, seed, Schedule.constant(500, 100), f);
    }

    @Test
    void sameSeedGivesTheSameStream() {
        EventGenerator.Faults f = new EventGenerator.Faults(0.2, 0.2, 500, 0.1, 0.5, 50);
        List<Planned> a = all(gen(7, f));
        List<Planned> b = all(gen(7, f));
        assertThat(a).hasSameSizeAs(b);
        for (int i = 0; i < a.size(); i++) {
            assertThat(a.get(i).key()).isEqualTo(b.get(i).key());
            assertThat(a.get(i).dueMs()).isEqualTo(b.get(i).dueMs());
            assertThat(a.get(i).delayMs()).isEqualTo(b.get(i).delayMs());
            assertThat(a.get(i).partition()).isEqualTo(b.get(i).partition());
            assertThat(a.get(i).duplicate()).isEqualTo(b.get(i).duplicate());
            assertThat(a.get(i).event()).isEqualTo(b.get(i).event());
        }
        assertThat(all(gen(8, f)).stream().map(Planned::key).toList())
                .isNotEqualTo(a.stream().map(Planned::key).toList());
    }

    @Test
    void sequenceNumbersPerKeyAreContiguousFromZero() {
        Map<String, Long> next = new HashMap<>();
        for (Planned p : all(gen(1, EventGenerator.Faults.NONE))) {
            assertThat(p.event().seq()).isEqualTo(next.getOrDefault(p.key(), 0L));
            next.merge(p.key(), 1L, Long::sum);
        }
        assertThat(next.values().stream().mapToLong(Long::longValue).sum()).isEqualTo(500);
    }

    @Test
    void validEventsParseAndCarryAValidChecksum() throws Exception {
        for (Planned p : all(gen(1, EventGenerator.Faults.NONE))) {
            OrderEvent parsed = OrderEvent.parse(p.event().withProducedAt(5).toJson().getBytes(StandardCharsets.UTF_8));
            assertThat(parsed.checksum()).isEqualTo(EventGenerator.expectedChecksum("duplicate", p.key(), p.event().seq()));
            assertThat(parsed.experimentId()).isEqualTo("duplicate");
        }
    }

    @Test
    void invalidEventsAreRejectedByTheConsumersValidatorInFourWays() {
        List<Planned> invalid = all(gen(1, new EventGenerator.Faults(0, 0, 0, 0.5, 0, 0))).stream()
                .filter(p -> !p.valid()).toList();
        assertThat(invalid.size()).isBetween(150, 350);
        Map<String, Integer> reasons = new HashMap<>();
        for (Planned p : invalid) {
            assertThat(p.key()).startsWith("bad-");
            assertThatThrownBy(() -> OrderEvent.parse(p.raw())).isInstanceOf(OrderEvent.InvalidEventException.class)
                    .satisfies(e -> reasons.merge(e.getMessage().split(":")[0], 1, Integer::sum));
        }
        assertThat(reasons.keySet()).containsExactlyInAnyOrder("malformed_json", "missing_field", "wrong_type",
                "checksum_mismatch");
    }

    @Test
    void duplicatesAreIdenticalCopiesRightAfterTheOriginal() {
        List<Planned> l = all(gen(3, new EventGenerator.Faults(0.3, 0, 0, 0, 0, 0)));
        long dups = l.stream().filter(Planned::duplicate).count();
        assertThat(dups).isBetween(90L, 210L);
        for (int i = 1; i < l.size(); i++) {
            if (l.get(i).duplicate()) {
                assertThat(l.get(i).event()).isEqualTo(l.get(i - 1).event());
            }
        }
    }

    @Test
    void splitKeysAlternatePartitionsAndProduceTheEarlierSequenceLater() {
        List<Planned> l = all(gen(3, new EventGenerator.Faults(0, 0, 0, 0, 1.0, 100)));
        Map<String, Integer> partitionOfEven = new HashMap<>();
        for (Planned p : l) {
            assertThat(p.partition()).isNotNull();
            if (p.event().seq() % 2 == 0) {
                assertThat(p.delayMs()).isEqualTo(100);
                partitionOfEven.putIfAbsent(p.key(), p.partition());
                assertThat(p.partition()).isEqualTo(partitionOfEven.get(p.key()));
            } else {
                assertThat(p.delayMs()).isZero();
                assertThat(p.partition()).isNotEqualTo(partitionOfEven.get(p.key()));
            }
        }
    }

    @Test
    void delayedEventsKeepTheirEventTimeAsRecordTimestamp() {
        List<Planned> l = all(gen(3, new EventGenerator.Faults(0, 0.5, 1500, 0, 0, 0)));
        assertThat(l.stream().filter(p -> p.delayMs() == 1500).allMatch(Planned::outOfBandTs)).isTrue();
        assertThat(l.stream().filter(p -> p.delayMs() == 0).noneMatch(Planned::outOfBandTs)).isTrue();
    }

    @Test
    void burstScheduleRaisesTheRateTenfoldForTheBurstWindow() {
        Schedule s = Schedule.burst(4, 10, 2, 3, 1);
        assertThat(s.total()).isEqualTo(8 + 120 + 4);
        assertThat(s.dueMs(0)).isZero();
        assertThat(s.dueMs(8)).isEqualTo(2000);
        assertThat(s.dueMs(9) - s.dueMs(8)).isEqualTo(25);
        assertThat(s.dueMs(8 + 120)).isEqualTo(5000);
        assertThat(s.dueMs(s.total() - 1)).isEqualTo(5000 + 3 * 250);
    }
}
