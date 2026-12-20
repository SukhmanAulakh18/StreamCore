package io.github.sukhmanaulakh18.streamcore.lab;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.labsample.SampleBug;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.apache.kafka.clients.admin.Admin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The Phase 5 gate (ADR-0020): every experiment is run with the seeded bug(s) it catches turned on (the report must
 * fail the invariant that belongs to the bug, with evidence) and with no bugs (every invariant must pass). Uses the
 * default settings of each experiment, which are small enough for CI.
 */
class LabGateTest {

    /** (experiment, bug) -> invariants that must fail. Written out here, independent of the catalogue. */
    private static final Map<String, Set<String>> MUST_FAIL = Map.ofEntries(
            Map.entry("duplicate/not_idempotent", Set.of("no_duplicates")),
            Map.entry("delay/parallel_breaks_order", Set.of("per_key_order")),
            Map.entry("reorder/parallel_breaks_order", Set.of("per_key_order")),
            Map.entry("invalid_schema/crash_on_invalid", Set.of("invalid_to_dlq", "no_loss")),
            Map.entry("slow_consumer/slow_poll_loop", Set.of("lag_recovers")),
            Map.entry("consumer_crash/commit_before_process", Set.of("no_loss")),
            Map.entry("consumer_crash/not_idempotent", Set.of("no_duplicates")),
            Map.entry("dependency_failure/no_dependency_timeout", Set.of("no_loss")),
            Map.entry("burst/slow_poll_loop", Set.of("lag_recovers")),
            Map.entry("saturation/unbounded_buffer", Set.of("bounded_memory")));

    @BeforeAll
    static void start() {
        LabInfra.start();
    }

    static Stream<Arguments> buggyRuns() {
        List<Arguments> out = new ArrayList<>();
        for (Experiment e : ExperimentCatalog.experiments()) {
            for (String bug : e.catches()) {
                out.add(Arguments.of(e.id(), bug));
            }
        }
        return out.stream().filter(a -> only(a.get()[0].toString()));
    }

    /** LAB_GATE_ONLY=<experiment id> restricts the gate to one experiment while debugging. */
    private static boolean only(String experiment) {
        String o = System.getenv("LAB_GATE_ONLY");
        return o == null || o.isBlank() || o.equals(experiment);
    }

    static Stream<String> cleanRuns() {
        return ExperimentCatalog.experiments().stream().map(Experiment::id).filter(LabGateTest::only);
    }

    @ParameterizedTest(name = "{0} with {1}: fails")
    @MethodSource("buggyRuns")
    void seededBugIsCaught(String experiment, String bug) {
        LabReport report = run(experiment, Set.of(SampleBug.fromId(bug)));

        Set<String> mustFail = MUST_FAIL.get(experiment + "/" + bug);
        assertThat(mustFail).as("mapping for %s/%s", experiment, bug).isNotNull();
        assertThat(report.status()).as(describe(report)).isEqualTo("failed");
        for (String inv : mustFail) {
            InvariantResult r = report.invariants().stream().filter(i -> i.invariant().equals(inv)).findFirst()
                    .orElseThrow();
            assertThat(r.passed()).as("%s must fail with %s%n%s", inv, bug, describe(report)).isFalse();
            assertThat(r.evidence()).as("evidence of " + inv).isNotEmpty();
        }
        assertThat(report.cleanup()).isEqualTo("done");
    }

    @ParameterizedTest(name = "{0} with no bugs: passes")
    @MethodSource("cleanRuns")
    void correctConsumerPasses(String experiment) {
        LabReport report = run(experiment, Set.of());

        assertThat(report.status()).as(describe(report)).isEqualTo("passed");
        assertThat(report.invariants()).extracting(InvariantResult::invariant)
                .containsExactlyInAnyOrderElementsOf(ExperimentCatalog.get(ExperimentId.fromId(experiment)).invariants());
        assertThat(report.baseline()).containsEntry("completed", true);
        assertThat(report.limitHit()).isNull();
        assertThat(report.cleanup()).isEqualTo("done");
    }

    @Test
    void dependencyFailureIsUnavailableWithoutToxiproxy() {
        LabRunRequest req = LabRunRequest.of(ExperimentId.DEPENDENCY_FAILURE, Map.of(), Set.of());
        org.assertj.core.api.Assertions
                .assertThatThrownBy(() -> LabRunner.run(req, LabInfra.targetWithoutToxiproxy(), null, null))
                .isInstanceOf(LabException.Unavailable.class).hasMessageContaining("Toxiproxy");
    }

    @AfterAll
    static void nothingLeftBehind() throws Exception {
        Target t = LabInfra.target();
        try (Admin admin = Admin.create(KafkaOps.clientProperties(t))) {
            Set<String> topics = new HashSet<>(admin.listTopics().names().get(30, TimeUnit.SECONDS));
            assertThat(topics).noneMatch(n -> n.startsWith("lab-"));
        }
        try (Connection c = DriverManager.getConnection(t.jdbcUrl(), t.jdbcUser(), t.jdbcPassword());
                ResultSet rs = c.createStatement().executeQuery(
                        "select count(*) from information_schema.tables where table_name like 'lab\\_effects\\_%'")) {
            rs.next();
            assertThat(rs.getInt(1)).as("leftover effect tables").isZero();
        }
    }

    private static LabReport run(String experiment, Set<SampleBug> bugs) {
        LabRunRequest req = LabRunRequest.of(ExperimentId.fromId(experiment), Map.of(), bugs);
        long t0 = System.nanoTime();
        LabReport report = LabRunner.run(req, LabInfra.target(),
                (phase, msg) -> System.out.printf("  +%d ms [%s] %s%n", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0), phase, msg),
                new CancellationToken());
        System.out.printf("GATE %s bugs=%s -> %s in %d ms%n", experiment, bugs, report.status(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0));
        return report;
    }

    private static String describe(LabReport r) {
        return "baseline=" + r.baseline() + "\nfault=" + r.fault() + "\ninvariants=" + r.invariants();
    }
}
