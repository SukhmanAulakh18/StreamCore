package io.github.sukhmanaulakh18.streamcore.lab.cli;

import io.github.sukhmanaulakh18.streamcore.lab.CancellationToken;
import io.github.sukhmanaulakh18.streamcore.lab.Experiment;
import io.github.sukhmanaulakh18.streamcore.lab.ExperimentCatalog;
import io.github.sukhmanaulakh18.streamcore.lab.ExperimentId;
import io.github.sukhmanaulakh18.streamcore.lab.InvariantResult;
import io.github.sukhmanaulakh18.streamcore.lab.LabCleanup;
import io.github.sukhmanaulakh18.streamcore.lab.LabException;
import io.github.sukhmanaulakh18.streamcore.lab.LabReport;
import io.github.sukhmanaulakh18.streamcore.lab.LabRunRequest;
import io.github.sukhmanaulakh18.streamcore.lab.LabRunner;
import io.github.sukhmanaulakh18.streamcore.lab.Target;
import io.github.sukhmanaulakh18.streamcore.labsample.SampleBug;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code streamcore-lab}: runs reliability experiments against a sandbox Kafka. Exit code 0: all invariants passed,
 * 1: an invariant failed, 2: the run could not be completed or the command line is wrong.
 */
public final class LabCli {
    private static final String USAGE = """
            Usage:
              streamcore-lab list
              streamcore-lab run <experiment> --bootstrap <servers> --jdbc-url <url> --jdbc-user <user>
                  --jdbc-password-env <VAR> [--toxiproxy http://127.0.0.1:8474] [--bug <id>]... [--set key=value]...
                  [--out report.json] [--kafka-properties file] [--toxiproxy-listen-port 8666]
                  [--toxiproxy-client-host 127.0.0.1] [--toxiproxy-client-port 8666]
                  [--toxiproxy-upstream-host host.docker.internal]
              streamcore-lab cleanup --bootstrap <servers> --jdbc-url <url> --jdbc-user <user>
                  --jdbc-password-env <VAR> --older-than <30m|2h|1d|0> [--dry-run] [--toxiproxy URL]

            Only point it at a sandbox cluster: it creates and deletes topics. The password is read from the
            environment variable named by --jdbc-password-env, never from the command line.
            """;

    private LabCli() {}

    public static void main(String[] args) {
        System.exit(execute(args, System.getenv(), System.out, System.err));
    }

    public static int execute(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        CliArgs a;
        try {
            a = CliArgs.parse(args);
        } catch (CliArgs.UsageException e) {
            err.println("error: " + e.getMessage());
            err.println();
            err.print(USAGE);
            return 2;
        }
        try {
            return switch (a.command()) {
                case "list" -> list(out);
                case "run" -> run(a, env, out);
                default -> cleanup(a, env, out);
            };
        } catch (IllegalArgumentException | LabException | IOException e) {
            err.println("error: " + e.getMessage());
            return 2;
        }
    }

    private static int list(PrintStream out) {
        for (Experiment e : ExperimentCatalog.experiments()) {
            out.println(e.id() + "  -  " + e.name());
            out.println("    " + e.description());
            out.println("    invariants: " + String.join(", ", e.invariants()));
            out.println("    catches:    " + String.join(", ", e.catches()));
            out.println("    defaults:   " + e.defaults());
        }
        out.println();
        out.println("Sample bugs (--bug):");
        for (var b : ExperimentCatalog.sampleBugs()) {
            out.println("  " + b.id() + "  -  " + b.description());
        }
        return 0;
    }

    private static int run(CliArgs a, Map<String, String> env, PrintStream out) throws IOException {
        ExperimentId id = ExperimentId.fromId(a.experiment());
        Set<SampleBug> bugs = new LinkedHashSet<>();
        for (String b : a.bugs()) {
            bugs.add(SampleBug.fromId(b));
        }
        Target target = target(a, env);
        Map<String, Object> config = new HashMap<>(a.settings());
        LabRunRequest request = LabRunRequest.of(id, config, bugs);
        out.println("Run " + request.runId() + ": " + id.id() + (bugs.isEmpty() ? "" : " with bugs " + a.bugs()));
        LabReport report = LabRunner.run(request, target, (phase, msg) -> out.println("[" + phase + "] " + msg),
                new CancellationToken());
        JsonMapper mapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
        if (a.out() != null) {
            Files.writeString(Path.of(a.out()), mapper.writeValueAsString(report));
            out.println("Report written to " + a.out());
        }
        printSummary(report, out);
        return report.status().equals("passed") ? 0 : 1;
    }

    private static void printSummary(LabReport r, PrintStream out) {
        out.println();
        out.println("Result: " + r.status().toUpperCase(Locale.ROOT) + "   (cleanup: " + r.cleanup()
                + (r.limitHit() == null ? "" : ", limit hit: " + r.limitHit()) + ")");
        out.println("Baseline: " + r.baseline());
        out.println("Fault:    " + r.fault());
        for (InvariantResult i : r.invariants()) {
            out.println((i.passed() ? "  PASS  " : "  FAIL  ") + i.invariant() + "  " + i.evidence());
        }
        out.println("Environment: " + r.environment());
    }

    private static int cleanup(CliArgs a, Map<String, String> env, PrintStream out) throws IOException {
        LabCleanup.Result res = LabCleanup.cleanup(target(a, env), a.olderThan(), a.dryRun(),
                (phase, msg) -> out.println("[" + phase + "] " + msg));
        res.topics().forEach(t -> out.println((a.dryRun() ? "would delete topic " : "deleted topic ") + t));
        res.tables().forEach(t -> out.println((a.dryRun() ? "would drop table " : "dropped table ") + t));
        res.proxies().forEach(t -> out.println((a.dryRun() ? "would delete proxy " : "deleted proxy ") + t));
        res.failures().forEach(f -> out.println("failed: " + f));
        return res.failures().isEmpty() ? 0 : 2;
    }

    private static Target target(CliArgs a, Map<String, String> env) throws IOException {
        String password = env.get(a.jdbcPasswordEnv());
        if (password == null) {
            throw new IllegalArgumentException("Environment variable " + a.jdbcPasswordEnv() + " is not set");
        }
        Map<String, String> kafka = new HashMap<>();
        if (a.kafkaPropertiesFile() != null) {
            Properties p = new Properties();
            try (InputStream in = Files.newInputStream(Path.of(a.kafkaPropertiesFile()))) {
                p.load(in);
            }
            p.stringPropertyNames().forEach(k -> kafka.put(k, p.getProperty(k)));
        }
        Target.Toxiproxy t = a.toxiproxyApi() == null ? null
                : new Target.Toxiproxy(URI.create(a.toxiproxyApi()), a.toxiproxyListenPort(), a.toxiproxyClientHost(),
                        a.toxiproxyClientPort(), a.toxiproxyUpstreamHost());
        return new Target(a.bootstrap(), kafka, a.jdbcUrl(), a.jdbcUser(), password, t);
    }
}
