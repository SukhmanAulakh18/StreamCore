package io.github.sukhmanaulakh18.streamcore.loadgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.engine.log.FlushPolicy;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class ConfigTest {
    @Test
    void parsesAllArguments() {
        Config c = Config.parse(("--host h --port 99 --topic t --partitions 3 --workload mixed --rate 250.5 --connections 8 "
                + "--record-bytes 100 --batch 4 --duration 2m --warmup 500ms --out /o --create-topic "
                + "--embedded-server /d --flush-policy EVERY_APPEND").split(" "));
        assertThat(c.host()).isEqualTo("h");
        assertThat(c.port()).isEqualTo(99);
        assertThat(c.partitions()).isEqualTo(3);
        assertThat(c.workload()).isEqualTo(Config.Workload.MIXED);
        assertThat(c.rate()).isEqualTo(250.5);
        assertThat(c.connections()).isEqualTo(8);
        assertThat(c.recordBytes()).isEqualTo(100);
        assertThat(c.batch()).isEqualTo(4);
        assertThat(c.duration()).isEqualTo(Duration.ofMinutes(2));
        assertThat(c.warmup()).isEqualTo(Duration.ofMillis(500));
        assertThat(c.createTopic()).isTrue();
        assertThat(c.embeddedDataDir()).isNotNull();
        assertThat(c.flushPolicy()).isEqualTo(FlushPolicy.EVERY_APPEND);
    }

    @Test
    void defaults() {
        Config c = Config.parse(new String[] {"--rate", "10", "--out", "o"});
        assertThat(c.duration()).isEqualTo(Duration.ofSeconds(60));
        assertThat(c.warmup()).isEqualTo(Duration.ofSeconds(10));
        assertThat(c.connections()).isEqualTo(4);
        assertThat(c.workload()).isEqualTo(Config.Workload.PRODUCE);
        assertThat(c.flushPolicy()).isEqualTo(FlushPolicy.OS_PAGE_CACHE);
    }

    @Test
    void rejectsBadInput() {
        assertThatThrownBy(() -> Config.parse(new String[] {"--out", "o"})).hasMessageContaining("--rate");
        assertThatThrownBy(() -> Config.parse(new String[] {"--rate", "1"})).hasMessageContaining("--out");
        assertThatThrownBy(() -> Config.parse(new String[] {"--rate", "x", "--out", "o"})).hasMessageContaining("invalid number");
        assertThatThrownBy(() -> Config.parse(new String[] {"--bogus"})).hasMessageContaining("unknown argument");
        assertThatThrownBy(() -> Config.parse(new String[] {"--rate"})).hasMessageContaining("missing value");
        assertThatThrownBy(() -> Config.parse(new String[] {"--rate", "1", "--out", "o", "--duration", "5x"}))
                .hasMessageContaining("invalid duration");
    }
}
