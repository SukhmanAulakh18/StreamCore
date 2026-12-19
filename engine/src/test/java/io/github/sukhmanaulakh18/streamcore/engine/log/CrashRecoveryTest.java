package io.github.sukhmanaulakh18.streamcore.engine.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real crashes: a child JVM appends and is killed with SIGKILL. Every offset it printed (acknowledged) must be present
 * after reopening. This covers process death only, not OS crash or power loss.
 */
class CrashRecoveryTest {

    @TempDir
    Path dir;

    @Test
    @Timeout(180)
    void everyAcknowledgedRecordSurvivesSigkill_everyAppend_single() throws Exception {
        rounds(5, FlushPolicy.EVERY_APPEND, "single", 200);
    }

    @Test
    @Timeout(180)
    void everyAcknowledgedRecordSurvivesSigkill_everyAppend_batch() throws Exception {
        rounds(3, FlushPolicy.EVERY_APPEND, "batch", 300);
    }

    /**
     * A process crash keeps data already handed to the OS page cache, so acknowledged records must survive even
     * without fsync. This test does NOT cover OS crash or power loss, which no test here can.
     */
    @Test
    @Timeout(180)
    void everyAcknowledgedRecordSurvivesSigkill_osPageCache_single() throws Exception {
        rounds(3, FlushPolicy.OS_PAGE_CACHE, "single", 200);
    }

    private void rounds(int rounds, FlushPolicy policy, String mode, int minAcks) throws Exception {
        for (int round = 0; round < rounds; round++) {
            long maxAcked = runAndKill(dir, policy, mode, minAcks, round);
            try (Log log = Log.open(dir, CrashWriter.config(policy))) {
                assertThat(log.endOffset()).as("round %d", round).isGreaterThan(maxAcked);
                for (long off = 0; off <= maxAcked; off++) {
                    List<Record> recs = log.read(off, 4096);
                    assertThat(recs).as("round %d offset %d", round, off).isNotEmpty();
                    assertThat(recs.get(0).offset()).isEqualTo(off);
                    assertThat(new String(recs.get(0).value(), StandardCharsets.UTF_8))
                            .as("round %d offset %d", round, off)
                            .isEqualTo("v" + off);
                }
                log.verify();
            }
        }
    }

    private static long countAcks(Path file) throws IOException {
        return Files.readAllLines(file).stream().filter(l -> !l.isEmpty()).count();
    }

    private static long runAndKill(Path dir, FlushPolicy policy, String mode, int minAcks, int round)
            throws Exception {
        long seed = System.nanoTime();
        Random random = new Random(seed);
        int target = minAcks + random.nextInt(minAcks + 1);
        String ctx = "seed=" + seed + " round=" + round + " mode=" + mode;

        // Stdout goes to a file: Process.destroyForcibly closes the pipe, which would lose acks still buffered in it.
        Path acks = Files.createTempFile("crash-acks", ".txt");
        Process process = new ProcessBuilder(
                        ProcessHandle.current().info().command().orElseThrow(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        CrashWriter.class.getName(),
                        dir.toString(),
                        policy.name(),
                        mode)
                .redirectOutput(acks.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        try {
            while (process.isAlive() && countAcks(acks) < target && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
        } finally {
            process.destroyForcibly();
        }
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("child exited, " + ctx).isTrue();
        long max = -1;
        long count = 0;
        for (String line : Files.readAllLines(acks)) {
            if (line.isEmpty() || !line.chars().allMatch(Character::isDigit)) continue;
            max = Math.max(max, Long.parseLong(line));
            count++;
        }
        Files.deleteIfExists(acks);
        if (count < target) {
            fail("child ended early (exit " + process.exitValue() + ") with " + count + " acks, want " + target + ", " + ctx);
        }
        assertThat(max).as("acknowledged offsets, " + ctx).isGreaterThanOrEqualTo(target - 1);
        return max;
    }
}
