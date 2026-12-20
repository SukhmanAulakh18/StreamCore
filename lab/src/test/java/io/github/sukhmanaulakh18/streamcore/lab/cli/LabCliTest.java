package io.github.sukhmanaulakh18.streamcore.lab.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LabCliTest {

    private static final String[] BASE = {"--bootstrap", "k:9094", "--jdbc-url", "jdbc:postgresql://h/db",
            "--jdbc-user", "u", "--jdbc-password-env", "PW"};

    private static String[] concat(String[] head, String... tail) {
        String[] r = new String[head.length + tail.length];
        System.arraycopy(head, 0, r, 0, head.length);
        System.arraycopy(tail, 0, r, head.length, tail.length);
        return r;
    }

    @Test
    void parsesRunWithRepeatedBugAndSetOptions() {
        CliArgs a = CliArgs.parse(concat(new String[] {"run", "duplicate"}, concat(BASE, "--bug", "not_idempotent",
                "--bug=crash_on_invalid", "--set", "events=50", "--set", "duplicateRatio=0.5", "--out", "r.json",
                "--toxiproxy", "http://127.0.0.1:8474")));
        assertThat(a.command()).isEqualTo("run");
        assertThat(a.experiment()).isEqualTo("duplicate");
        assertThat(a.bootstrap()).isEqualTo("k:9094");
        assertThat(a.jdbcPasswordEnv()).isEqualTo("PW");
        assertThat(a.bugs()).containsExactly("not_idempotent", "crash_on_invalid");
        assertThat(a.settings()).containsEntry("events", "50").containsEntry("duplicateRatio", "0.5");
        assertThat(a.out()).isEqualTo("r.json");
        assertThat(a.toxiproxyApi()).isEqualTo("http://127.0.0.1:8474");
        assertThat(a.toxiproxyListenPort()).isEqualTo(8666);
        assertThat(a.toxiproxyClientPort()).isEqualTo(8666);
    }

    @Test
    void parsesCleanupAndDurations() {
        CliArgs a = CliArgs.parse(concat(new String[] {"cleanup"}, concat(BASE, "--older-than", "90m", "--dry-run")));
        assertThat(a.olderThan()).isEqualTo(Duration.ofMinutes(90));
        assertThat(a.dryRun()).isTrue();
        assertThat(CliArgs.duration("1d")).isEqualTo(Duration.ofDays(1));
        assertThat(CliArgs.duration("0")).isEqualTo(Duration.ZERO);
        assertThatThrownBy(() -> CliArgs.duration("5x")).isInstanceOf(CliArgs.UsageException.class);
        assertThatThrownBy(() -> CliArgs.parse(concat(new String[] {"cleanup"}, BASE)))
                .hasMessageContaining("--older-than");
    }

    @Test
    void aPasswordOnTheCommandLineIsRejected() {
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"run", "duplicate", "--bootstrap", "k", "--jdbc-url", "u",
                "--jdbc-user", "u", "--jdbc-password", "hunter2"}))
                .isInstanceOf(CliArgs.UsageException.class).hasMessageContaining("--jdbc-password-env")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("hunter2"));
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"list", "--jdbc-password=hunter2"}))
                .isInstanceOf(CliArgs.UsageException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("hunter2"));
    }

    @Test
    void rejectsMissingAndUnknownArguments() {
        assertThatThrownBy(() -> CliArgs.parse(new String[] {})).isInstanceOf(CliArgs.UsageException.class);
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"fly"})).isInstanceOf(CliArgs.UsageException.class);
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"run"})).hasMessageContaining("experiment");
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"run", "duplicate", "--bootstrap", "k"}))
                .hasMessageContaining("--jdbc-url");
        assertThatThrownBy(() -> CliArgs.parse(concat(new String[] {"run", "duplicate"}, concat(BASE, "--wat", "1"))))
                .hasMessageContaining("--wat");
        assertThatThrownBy(() -> CliArgs.parse(concat(new String[] {"run", "duplicate"}, concat(BASE, "--set", "x"))))
                .hasMessageContaining("key=value");
    }

    private static int exec(Map<String, String> env, ByteArrayOutputStream out, ByteArrayOutputStream err,
            String... args) {
        return LabCli.execute(args, env, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @Test
    void listPrintsTheCatalogueAndExitsZero() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(exec(Map.of(), out, new ByteArrayOutputStream(), "list")).isZero();
        String s = out.toString(StandardCharsets.UTF_8);
        for (String id : new String[] {"duplicate", "delay", "reorder", "invalid_schema", "slow_consumer",
                "consumer_crash", "dependency_failure", "burst", "saturation", "commit_before_process",
                "slow_poll_loop"}) {
            assertThat(s).contains(id);
        }
    }

    @Test
    void usageErrorsExitTwoAndNeverEchoThePassword() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = exec(Map.of(), new ByteArrayOutputStream(), err, "run", "duplicate", "--jdbc-password", "hunter2");
        assertThat(code).isEqualTo(2);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("--jdbc-password-env").doesNotContain("hunter2");
    }

    @Test
    void anUnsetPasswordVariableOrUnknownExperimentExitsTwo() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(exec(Map.of(), new ByteArrayOutputStream(), err,
                concat(new String[] {"run", "duplicate"}, BASE))).isEqualTo(2);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("PW").doesNotContain("hunter2");
        ByteArrayOutputStream err2 = new ByteArrayOutputStream();
        assertThat(exec(Map.of("PW", "x"), new ByteArrayOutputStream(), err2,
                concat(new String[] {"run", "nonsense"}, BASE))).isEqualTo(2);
        assertThat(err2.toString(StandardCharsets.UTF_8)).contains("Unknown experiment");
    }

    @Test
    void dependencyFailureWithoutToxiproxyExitsTwoWithAClearError() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(exec(Map.of("PW", "x"), new ByteArrayOutputStream(), err,
                concat(new String[] {"run", "dependency_failure"}, BASE))).isEqualTo(2);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("Toxiproxy");
    }
}
