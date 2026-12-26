package io.github.sukhmanaulakh18.streamcore.cli;

import static io.github.sukhmanaulakh18.streamcore.client.FakeApi.CLUSTER;
import static io.github.sukhmanaulakh18.streamcore.client.FakeApi.REPORT;
import static io.github.sukhmanaulakh18.streamcore.client.FakeApi.TOKEN;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.client.FakeApi;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CliTest {

    private final FakeApi fake = new FakeApi();

    @TempDir Path home;

    @AfterEach
    void stop() {
        fake.close();
    }

    private record Result(int code, String out, String err) {
        String all() {
            return out + err;
        }
    }

    private Map<String, String> env() {
        Map<String, String> env = new HashMap<>();
        env.put("STREAMCORE_URL", fake.url());
        env.put("STREAMCORE_TOKEN", TOKEN);
        return env;
    }

    private Result run(Map<String, String> env, String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        int code = Cli.run(args, env, home, new PrintWriter(out, true), new PrintWriter(err, true));
        return new Result(code, out.toString(), err.toString());
    }

    private Result run(String... args) {
        return run(env(), args);
    }

    @Test
    void versionIsTheBuildVersion() {
        Result r = run("--version");
        assertThat(r.code()).isZero();
        assertThat(r.out().strip()).isEqualTo("streamcore " + System.getProperty("project.version"));
    }

    @Test
    void commandsPrintTables() {
        assertThat(run("clusters", "list").out()).contains("ID", "NAME", "SANDBOX", "Local Kafka");
        assertThat(run("topics", "list", CLUSTER).out()).contains("TOPIC", "orders");
        assertThat(run("topics", "describe", CLUSTER, "orders").out()).contains("PARTITION", "LEADER");
        assertThat(run("groups", "list", CLUSTER).out()).contains("GROUP", "billing");
        assertThat(run("groups", "lag", CLUSTER, "billing").out()).contains("total lag", "COMMITTED");
        assertThat(run("diagnostics", "get", CLUSTER, REPORT).out()).contains(": DONE");
    }

    @Test
    void aClusterCanBeNamed() {
        Result r = run("topics", "list", "Local Kafka");
        assertThat(r.code()).as(r.err()).isZero();
        assertThat(run("topics", "list", "nope").code()).isEqualTo(Cli.EXIT_API);
    }

    @Test
    void jsonOutputIsJson() {
        Result r = run("--output", "json", "clusters", "list");
        assertThat(r.code()).isZero();
        assertThat(r.out().strip()).startsWith("[").endsWith("]").contains("\"bootstrapServers\"");
        assertThat(run("clusters", "list", "--output", "JSON").out()).isEqualTo(r.out());
    }

    @Test
    void diagnoseWaitsUntilTheReportIsDone() {
        String path = "/api/v1/workspaces/local/clusters/" + CLUSTER + "/diagnostics/" + REPORT;
        String done = FakeApi.recorded("report");
        fake.on("GET", path, 200, done.replace("\"status\":\"DONE\"", "\"status\":\"RUNNING\"")).then("GET", path, 200, done);
        Result r = run("diagnose", CLUSTER, "--wait");
        assertThat(r.code()).as(r.err()).isZero();
        assertThat(r.out()).contains(": DONE");
        fake.on("GET", path, 200, done.replace("\"status\":\"DONE\"", "\"status\":\"FAILED\""));
        assertThat(run("diagnose", CLUSTER, "--wait").code()).isEqualTo(Cli.EXIT_API);
        fake.on("GET", path, 200, done.replace("\"status\":\"DONE\"", "\"status\":\"RUNNING\""));
        assertThat(run("diagnose", CLUSTER, "--wait", "--timeout", "0").code()).isEqualTo(Cli.EXIT_API);
    }

    @Test
    void replayPlanIsADryRunAndThereIsNoApproveCommand() {
        Result r = run("replay", "plan", "--source-cluster", CLUSTER, "--source-topic", "orders", "--partition", "0",
                "--from", "0", "--to", "4", "--target-cluster", CLUSTER, "--target-topic", "orders-copy");
        assertThat(r.code()).as(r.err()).isZero();
        assertThat(r.out()).contains("dry run", "console");
        assertThat(run("replay", "approve", "x").code()).isEqualTo(Cli.EXIT_USAGE);
        assertThat(fake.requests).noneSatisfy(q -> assertThat(q.path()).contains("approve"));
    }

    @Test
    void aTokenArgumentIsRefusedWithoutEchoingIt() {
        for (String[] args : List.of(
                new String[] {"--token", TOKEN, "clusters", "list"},
                new String[] {"clusters", "list", "--token=abc123secret"},
                new String[] {"clusters", "list", TOKEN},
                new String[] {"--url", fake.url(), "--token-file", TOKEN, "clusters", "list"})) {
            Result r = run(args);
            assertThat(r.code()).isEqualTo(Cli.EXIT_USAGE);
            assertThat(r.err()).contains("never accepted as an argument");
            assertThat(r.all()).doesNotContain(TOKEN).doesNotContain("abc123secret");
        }
        assertThat(fake.requests).isEmpty();
    }

    @Test
    void anAtFileArgumentIsNotExpanded() throws IOException {
        Path file = Files.writeString(home.resolve("secret"), "very-private-value");
        Result r = run("clusters", "list", "@" + file);
        assertThat(r.code()).isEqualTo(Cli.EXIT_USAGE);
        assertThat(r.all()).doesNotContain("very-private-value");
    }

    @Test
    void verboseOutputAndErrorsNeverShowTheToken() {
        Result ok = run("--verbose", "clusters", "list");
        assertThat(ok.err()).contains("> GET ", "Authorization: Bearer ***", "< 200").doesNotContain(TOKEN);
        fake.on("GET", "/api/v1/workspaces", 401, FakeApi.problem(401, "unauthorized", "Unauthorized", "Echo " + TOKEN));
        Result refused = run("--verbose", "clusters", "list");
        assertThat(refused.code()).isEqualTo(Cli.EXIT_AUTH);
        assertThat(refused.all()).doesNotContain(TOKEN);
        Result badToken = run(Map.of("STREAMCORE_URL", fake.url(), "STREAMCORE_TOKEN", "abc def"), "clusters", "list");
        assertThat(badToken.code()).isEqualTo(Cli.EXIT_USAGE);
        assertThat(badToken.all()).doesNotContain("abc def");
    }

    @Test
    void exitCodesFollowTheDocumentedTable() {
        String path = "/api/v1/workspaces/local/clusters";
        fake.on("GET", path, 403, FakeApi.problem(403, "forbidden", "Forbidden", "No."));
        assertThat(run("clusters", "list").code()).isEqualTo(3);
        fake.on("GET", path, 500, FakeApi.problem(500, "internal", "Error", "Boom."));
        assertThat(run("clusters", "list").code()).isEqualTo(1);
        assertThat(run("clusters", "list", "--nonsense").code()).isEqualTo(2);
        assertThat(run(Map.of(), "clusters", "list").code()).isEqualTo(2);
        assertThat(run(Map.of("STREAMCORE_URL", fake.url()), "clusters", "list").code()).isEqualTo(3);
        assertThat(run(Map.of("STREAMCORE_URL", "http://127.0.0.1:1", "STREAMCORE_TOKEN", TOKEN), "clusters", "list")
                .code()).isEqualTo(1);
        assertThat(run("--help").code()).isZero();
        assertThat(run().code()).isEqualTo(2);
    }

    @Test
    void loginWritesAnOwnerOnlyConfigThatLaterCommandsUse() throws IOException {
        Path tokenFile = Files.writeString(home.resolve("token"), TOKEN + "\n");
        Result login = run(Map.of(), "login", "--url", fake.url(), "--token-file", tokenFile.toString());
        assertThat(login.code()).as(login.err()).isZero();
        assertThat(login.all()).doesNotContain(TOKEN);
        Path config = home.resolve(".config/streamcore/config");
        assertThat(Files.readString(config)).contains("token-file=").doesNotContain(TOKEN);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(config))).isEqualTo("rw-------");
        assertThat(run(Map.of(), "clusters", "list").code()).isZero();
        assertThat(run(Map.of(), "login", "--url", fake.url()).code()).isEqualTo(2);
    }
}
