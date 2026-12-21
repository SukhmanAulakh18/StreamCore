package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Randomized fault test of the experimental replication: a seeded {@link Nemesis} injects kills, partitions, fetch
 * stalls and slow disks while producers and consumers run, then {@link HistoryChecker} validates the history.
 *
 * <p>Default: 5 seeds (1..5) of a 5 s fault phase, part of the normal {@code :engine:test}. Properties (system
 * properties of the test JVM, set by Gradle from {@code -P}):
 * <ul>
 *   <li>{@code faults.seeds} number of seeds, {@code faults.firstSeed} the first one (default 1)
 *   <li>{@code faults.seed} run exactly this seed (to reproduce a failure)
 *   <li>{@code faults.faultMillis} length of the fault phase per seed
 *   <li>{@code faults.out} directory for {@code summary.txt} and {@code seeds.tsv}
 * </ul>
 * The long run is {@code ./gradlew :engine:faultSoak -Pfaults.seeds=200}.
 */
@Timeout(value = 3, unit = java.util.concurrent.TimeUnit.HOURS)
class FaultTest {
    @TempDir Path dir;

    @Test
    void randomFaultsKeepTheReplicationInvariants() throws Exception {
        String single = System.getProperty("faults.seed");
        long first = single != null ? Long.parseLong(single) : Long.getLong("faults.firstSeed", 1L);
        int count = single != null ? 1 : Integer.getInteger("faults.seeds", 5);
        long faultMillis = Long.getLong("faults.faultMillis", 5000L);
        Path out = Path.of(System.getProperty("faults.out", "build/faults"));
        Files.createDirectories(out);

        List<FaultRun.Outcome> outcomes = new ArrayList<>();
        StringBuilder rows = new StringBuilder("seed\tok\tmillis\tsettle_ms\tacked_all\tacked_one\tlost_acks1\tduplicates\tcommitted\tfaults\n");
        long start = System.nanoTime();
        for (long seed = first; seed < first + count; seed++) {
            FaultRun.Outcome o;
            try {
                o = new FaultRun(seed, dir.resolve("seed-" + seed), Duration.ofMillis(faultMillis)).run();
            } catch (Exception | AssertionError e) {
                // A run that could not complete (for example a node that would not restart) is reported as failed,
                // never skipped, and the other seeds still run.
                o = new FaultRun.Outcome(seed, List.of("run aborted: " + e), new HistoryChecker.Stats(0, 0, 0, 0, 0, 0, 0, 0),
                        Map.of(), Map.of(), 0, 0, 0, 0, "");
            }
            outcomes.add(o);
            rows.append(seed).append('\t').append(o.ok()).append('\t').append(o.totalMillis()).append('\t')
                    .append(o.settleMillis()).append('\t').append(o.stats().ackedAll()).append('\t')
                    .append(o.stats().ackedOne()).append('\t').append(o.stats().lostAckedOne()).append('\t')
                    .append(o.stats().duplicates()).append('\t').append(o.stats().committedRecords()).append('\t')
                    .append(o.faults()).append('\n');
            if (!o.ok()) Files.writeString(out.resolve("failure-" + seed + ".txt"), o.report());
            deleteTree(dir.resolve("seed-" + seed));
            if (outcomes.size() % 10 == 0) {
                Files.writeString(out.resolve("summary.txt"), summary(outcomes, (System.nanoTime() - start) / 1_000_000));
            }
        }
        Files.writeString(out.resolve("seeds.tsv"), rows.toString());
        Files.writeString(out.resolve("summary.txt"), summary(outcomes, (System.nanoTime() - start) / 1_000_000));

        List<String> failures = outcomes.stream().filter(o -> !o.ok()).map(FaultRun.Outcome::report).limit(3).toList();
        assertThat(failures).as("failing seeds (report written to %s)", out).isEmpty();
    }

    private static String summary(List<FaultRun.Outcome> outcomes, long totalMillis) {
        Map<Nemesis.Fault, Integer> faults = new TreeMap<>();
        Map<String, Integer> errors = new TreeMap<>();
        long ackedAll = 0, ackedOne = 0, lostOne = 0, dups = 0, ooo = 0, regress = 0, committed = 0, obs = 0, attempts = 0, gaveUp = 0;
        long maxSeed = 0, maxSettle = 0, maxMillis = 0;
        int failed = 0;
        for (FaultRun.Outcome o : outcomes) {
            o.faults().forEach((k, v) -> faults.merge(k, v, Integer::sum));
            o.producerErrors().forEach((k, v) -> errors.merge(k, v, Integer::sum));
            ackedAll += o.stats().ackedAll();
            ackedOne += o.stats().ackedOne();
            lostOne += o.stats().lostAckedOne();
            dups += o.stats().duplicates();
            ooo += o.stats().outOfOrderDuplicates();
            regress += o.stats().hwRegressionsAcrossRestart();
            committed += o.stats().committedRecords();
            obs += o.stats().observations();
            attempts += o.produceAttempts();
            gaveUp += o.gaveUp();
            maxSettle = Math.max(maxSettle, o.settleMillis());
            maxMillis = Math.max(maxMillis, o.totalMillis());
            maxSeed = Math.max(maxSeed, o.seed());
            if (!o.ok()) failed++;
        }
        long totalFaults = faults.values().stream().mapToLong(Integer::longValue).sum();
        return "seeds run: " + outcomes.size() + " (last seed " + maxSeed + ")\n"
                + "seeds with violations: " + failed + "\n"
                + "wall time: " + totalMillis + " ms; slowest seed " + maxMillis + " ms; slowest settle " + maxSettle + " ms\n"
                + "faults injected (total " + totalFaults + "): " + faults + "\n"
                + "acknowledged acks=all records: " + ackedAll + "\n"
                + "acknowledged acks=1 records: " + ackedOne + ", of which missing from the final log: " + lostOne + "\n"
                + "duplicates in committed logs (retries): " + dups + ", out of order: " + ooo + "\n"
                + "HW decreases of a node in one epoch across a restart of that node: " + regress + "\n"
                + "records in committed logs: " + committed + "; consumer observations checked: " + obs + "\n"
                + "produce attempts: " + attempts + ", batches given up: " + gaveUp + "\n"
                + "producer and consumer errors by kind: " + errors + "\n";
    }

    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (var walk = Files.walk(p)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
        }
    }
}
