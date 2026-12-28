package io.github.sukhmanaulakh18.streamcore.cli;

import static io.github.sukhmanaulakh18.streamcore.client.FakeApi.CLUSTER;
import static io.github.sukhmanaulakh18.streamcore.client.FakeApi.REPLAY;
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
    void topicsCreateSendsOnlyTheSettingsGiven() {
        Result r = run("topics", "create", CLUSTER, "copies", "--partitions", "3", "--retention-ms", "60000");
        assertThat(r.code()).as(r.err()).isZero();
        assertThat(r.out()).contains("Created topic copies (3 partitions, replication factor 1).");
        assertThat(fake.requests).filteredOn(q -> q.method().equals("POST")).singleElement()
                .satisfies(q -> assertThat(q.body()).isEqualTo(
                        "{\"name\":\"copies\",\"partitions\":3,\"replicationFactor\":1,\"configs\":{\"retention.ms\":\"60000\"}}"));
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
    void replayPlanIsADryRun() {
        Result r = run("replay", "plan", "--source-cluster", CLUSTER, "--source-topic", "orders", "--partition", "0",
                "--from", "0", "--to", "4", "--target-cluster", CLUSTER, "--target-topic", "orders-copy");
        assertThat(r.code()).as(r.err()).isZero();
        assertThat(r.out()).contains("dry run", "console");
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

    private static final String REPLAYS = "/api/v1/workspaces/local/replays";

    @Test
    void replaysAreListedReadAndCancelled() {
        fake.on("GET", REPLAYS, 200, "{\"items\":[" + FakeApi.recorded("replay") + "],\"nextCursor\":null}");
        fake.on("POST", REPLAYS + "/" + REPLAY + "/cancel", 200, FakeApi.recorded("replay"));
        assertThat(run("replay", "list").out()).contains("STATE", REPLAY, "planned", "orders-copy");
        assertThat(run("replay", "list", "--state", "PLANNED").code()).isZero();
        assertThat(fake.requests).anySatisfy(q -> assertThat(q.query()).contains("status=planned"));
        assertThat(run("replay", "get", REPLAY).out()).contains("sandbox target", "Records 5");
        assertThat(run("--output", "json", "replay", "get", REPLAY).out()).contains("\"recordsDone\"");
        assertThat(run("replay", "cancel", REPLAY).code()).isZero();
        assertThat(fake.requests).anySatisfy(q -> assertThat(q.path()).endsWith("/cancel"));
    }

    /** Cancelling a running replay only takes the request; the state printed is the one after the worker stopped. */
    @Test
    void cancelPrintsTheStateAfterTheCancel() {
        String running = FakeApi.recorded("replay").replaceFirst("\"status\"\\s*:\\s*\"\\w+\"", "\"status\":\"running\"");
        fake.on("POST", REPLAYS + "/" + REPLAY + "/cancel", 200, running);
        fake.on("GET", REPLAYS + "/" + REPLAY, 200,
                running.replaceFirst("\"status\":\"running\"", "\"status\":\"cancelled\""));

        Result r = run("replay", "cancel", REPLAY);

        assertThat(r.code()).as(r.err()).isZero();
        assertThat(r.out()).contains(": cancelled").doesNotContain(": running");
    }

    @Test
    void aSandboxReplayIsApprovedWithoutAConfirmationTopic() {
        fake.on("POST", REPLAYS + "/" + REPLAY + "/approve", 200, FakeApi.recorded("replay"));
        assertThat(run("replay", "approve", REPLAY).code()).isZero();
        assertThat(fake.requests).filteredOn(q -> q.path().endsWith("/approve")).singleElement()
                .satisfies(q -> assertThat(q.body()).isEmpty());
    }

    @Test
    void aRefusedProductionApprovalPrintsTheServersMessageAndExitsOne() {
        String message = "A production replay cannot be approved with an access token or an API key.";
        fake.on("GET", REPLAYS + "/" + REPLAY, 200,
                FakeApi.recorded("replay").replace("\"production\":false", "\"production\":true"));
        fake.on("POST", REPLAYS + "/" + REPLAY + "/approve", 403, FakeApi.problem(403, "forbidden", "Forbidden", message));
        Result r = run("replay", "approve", REPLAY);
        assertThat(r.code()).isEqualTo(Cli.EXIT_API);
        assertThat(r.err()).contains(message);

        fake.on("GET", REPLAYS + "/" + REPLAY, 200, FakeApi.recorded("replay"));
        assertThat(run("replay", "approve", REPLAY).code()).isEqualTo(Cli.EXIT_AUTH);
    }

    @Test
    void theConfigFileFollowsXdgThenHomeThenTheUserHome(@TempDir Path xdg, @TempDir Path homeVariable) {
        Settings none = new Settings(Map.of(), home);
        assertThat(none.configFile()).isEqualTo(home.resolve(".config/streamcore/config"));
        assertThat(new Settings(Map.of("HOME", homeVariable.toString()), home).configFile())
                .isEqualTo(homeVariable.resolve(".config/streamcore/config"));
        assertThat(new Settings(Map.of("HOME", homeVariable.toString(), "XDG_CONFIG_HOME", xdg.toString()), home)
                .configFile()).isEqualTo(xdg.resolve("streamcore/config"));
        assertThat(new Settings(Map.of("XDG_CONFIG_HOME", "relative", "HOME", ""), home).configFile())
                .isEqualTo(none.configFile());
    }

    /** The documented examples must work against the demo stack: its cluster, topics and consumer group. */
    @Test
    void theDocumentedExamplesUseNamesTheDemoStackHas() throws IOException {
        String docs = Files.readString(Path.of("../docs/cli/README.md"));
        String examples = docs.substring(docs.indexOf("## Examples"), docs.indexOf("## Java client")).replace("\\\n", " ");
        String demo = "../demo-producer/src/main/java/io/github/sukhmanaulakh18/streamcore/demo/";
        List<String> topics = matches(Files.readString(Path.of(demo + "RecordGenerator.java")),
                "static final String (?:ORDERS|PAYMENTS|CUSTOMER_EVENTS) = \"([^\"]+)\"");
        List<String> groups = matches(Files.readString(Path.of(demo + "DemoApp.java")),
                "static final String \\w+ = \"([a-z]+-[a-z-]+)\"");
        List<String> clusters = matches(Files.readString(Path.of("../docker-compose.yml")),
                "STREAMCORE_SEEDCLUSTERS_0_NAME: (\\S+)");

        assertThat(matches(examples, "(?:topics describe|--\\w+-topic) (?:local-\\S+ )?(\\S+)"))
                .isNotEmpty().isSubsetOf(topics);
        assertThat(matches(examples, "groups lag \\S+ (\\S+)")).isNotEmpty().isSubsetOf(groups);
        assertThat(matches(examples, "(?:--\\w+-cluster|describe|lag|list|diagnose) (local-\\S+)"))
                .isNotEmpty().isSubsetOf(clusters);
    }

    /** A documented {@code docker compose run|exec|logs ... SERVICE} must name a service of one of the two stacks. */
    @Test
    void documentedComposeCommandsNameRealServices() throws IOException {
        var services = new java.util.HashSet<String>();
        for (String file : List.of("../docker-compose.yml", "../deploy/production/compose.yaml")) {
            String yaml = Files.readString(Path.of(file));
            String block = yaml.substring(yaml.indexOf("\nservices:") + 10);
            block = block.split("\n(?=[a-z])", 2)[0];
            services.addAll(matches(block, "(?m)^  ([a-z0-9_-]+):"));
        }
        assertThat(services).contains("app", "postgres").doesNotContain("control-plane");

        var documents = new java.util.ArrayList<Path>(List.of(Path.of("../README.md")));
        for (String dir : List.of("../docs", "../deploy", "../scripts")) {
            try (var tree = Files.walk(Path.of(dir))) {
                tree.filter(f -> f.toString().endsWith(".md") || f.toString().endsWith(".sh")).forEach(documents::add);
            }
        }
        var unknown = new java.util.ArrayList<String>();
        int checked = 0;
        for (Path document : documents) {
            String text = Files.readString(document).replace("\\\n", " ");
            for (String service : matches(text, "\\bcompose (?:run|exec|logs|up|pull|restart|stop|start|ps)"
                    + "(?: +-{1,2}[A-Za-z][\\w-]*(?:=\\S+)?)* +([a-z][a-z0-9_-]*)(?![\\w=-])")) {
                checked++;
                if (!services.contains(service)) {
                    unknown.add(document + ": " + service);
                }
            }
        }
        assertThat(checked).isGreaterThan(10);
        assertThat(unknown).isEmpty();
    }

    private static List<String> matches(String text, String regex) {
        return java.util.regex.Pattern.compile(regex).matcher(text).results().map(m -> m.group(1)).toList();
    }
}
