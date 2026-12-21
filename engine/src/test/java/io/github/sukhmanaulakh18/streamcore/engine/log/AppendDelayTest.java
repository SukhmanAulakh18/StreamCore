package io.github.sukhmanaulakh18.streamcore.engine.log;

import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.bytes;
import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.small;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The slow-disk test seam: delays an append by at least the set time and never changes what is stored. */
class AppendDelayTest {
    @TempDir Path dir;

    @Test
    void appendsAreDelayedOnlyWhileTheDelayIsSet() throws Exception {
        try (Log log = Log.open(dir, small())) {
            log.append(bytes("k"), bytes("fast"));
            log.setAppendDelayForTesting(Duration.ofMillis(120));
            long t1 = System.nanoTime();
            log.append(bytes("k"), bytes("slow"));
            long slowMs = (System.nanoTime() - t1) / 1_000_000;
            log.setAppendDelayForTesting(Duration.ZERO);
            log.append(bytes("k"), bytes("fast again"));
            assertThat(slowMs).isGreaterThanOrEqualTo(120);
            assertThat(log.endOffset()).isEqualTo(3);
            log.verify();
        }
    }
}
