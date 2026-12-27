package io.github.sukhmanaulakh18.streamcore.engine.log;

import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.bytes;
import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.str;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A failed append or flush leaves memory and disk possibly disagreeing: the log must refuse use until reopened. */
class AppendFailureTest {

    @TempDir
    Path dir;

    /** Two of these fit in a segment of {@link TestLogs#small()}, a third does not. */
    private static Log.Entry big(int n) {
        return Log.Entry.of(null, bytes("v" + n + "-" + "x".repeat(400)));
    }

    @Test
    void aFailedRollInTheMiddleOfABatchStopsTheLogAndReopeningRecoversIt() throws IOException {
        // A directory where the next segment file belongs makes the roll at offset 2 fail with a real IOException.
        Path blocker = dir.resolve(Segment.fileName(2, ".log"));
        try (Log log = Log.open(dir, TestLogs.small())) {
            assertThat(log.append(List.of(big(0)))).isZero();
            Files.createDirectory(blocker);

            // Offset 1 is written to the first segment, then the roll for offset 2 fails.
            assertThatThrownBy(() -> log.append(List.of(big(1), big(2), big(3)))).isInstanceOf(IOException.class);

            // Without fail-stop this rolls a segment at offset 1, on top of the record already written there.
            assertThatThrownBy(() -> log.append(List.of(big(4))))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("must be reopened");
            assertThatThrownBy(() -> log.append(bytes("k"), bytes("small")))
                    .isInstanceOf(IllegalStateException.class);
        }
        Files.delete(blocker);

        try (Log log = Log.open(dir, TestLogs.small())) {
            log.verify();
            // The acknowledged record is there; the one written by the failed batch survived too, in place.
            assertThat(log.endOffset()).isEqualTo(2);
            assertThat(log.read(0, 4096)).extracting(Record::offset).containsExactly(0L, 1L);
            assertThat(log.read(0, 4096)).extracting(r -> str(r.value()).substring(0, 2)).containsExactly("v0", "v1");
            assertThat(log.append(List.of(big(5)))).isEqualTo(2);
        }
    }

    @Test
    void aFailedFlushStopsTheLog() throws IOException {
        try (Log log = Log.open(dir, TestLogs.small().withFlushPolicy(FlushPolicy.OS_PAGE_CACHE))) {
            log.append(bytes("k"), bytes("a"));
            // An interrupted thread makes FileChannel.force throw a real IOException.
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(log::flush).isInstanceOf(IOException.class);
            } finally {
                Thread.interrupted();
            }
            assertThatThrownBy(() -> log.append(bytes("k"), bytes("b")))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("must be reopened");
        } catch (java.nio.channels.ClosedChannelException expected) {
            // close() cannot flush the channel the interrupt closed
        }
    }
}
