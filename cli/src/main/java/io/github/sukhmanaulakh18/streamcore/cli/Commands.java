package io.github.sukhmanaulakh18.streamcore.cli;

import io.github.sukhmanaulakh18.streamcore.client.Models;
import io.github.sukhmanaulakh18.streamcore.client.StreamcoreApiException;
import io.github.sukhmanaulakh18.streamcore.client.StreamcoreClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.ScopeType;
import picocli.CommandLine.Spec;

/** The command tree. */
final class Commands {

    private Commands() {}

    enum Output { TABLE, JSON }

    @Command(name = "streamcore", mixinStandardHelpOptions = true, versionProvider = Version.class,
            description = "Command line client of a StreamCore control plane.",
            subcommands = {Login.class, Clusters.class, Topics.class, Groups.class, Diagnose.class, Diagnostics.class,
                    Replay.class},
            footer = {"", "The access token comes from STREAMCORE_TOKEN or --token-file, never from an argument.",
                    "Exit codes: 0 ok, 1 API error, 2 usage error, 3 authentication or authorisation error."})
    static final class Root implements Callable<Integer> {

        private final Settings settings;

        @Spec CommandSpec spec;

        @Option(names = "--url", scope = ScopeType.INHERIT, description = "Server URL (env STREAMCORE_URL).")
        String url;

        @Option(names = "--token-file", scope = ScopeType.INHERIT, paramLabel = "FILE",
                description = "File holding the access token.")
        Path tokenFile;

        @Option(names = "--workspace", scope = ScopeType.INHERIT, paramLabel = "SLUG",
                description = "Workspace (env STREAMCORE_WORKSPACE; default: the token's workspace).")
        String workspace;

        @Option(names = "--output", scope = ScopeType.INHERIT, paramLabel = "table|json", defaultValue = "table",
                description = "Output format (default: table).")
        Output output;

        @Option(names = "--verbose", scope = ScopeType.INHERIT,
                description = "Log requests to standard error; the token is redacted.")
        boolean verbose;

        Root(Settings settings) {
            this.settings = settings;
        }

        @Override
        public Integer call() {
            spec.commandLine().usage(spec.commandLine().getErr());
            return Cli.EXIT_USAGE;
        }

        StreamcoreClient client(String serverUrl, String token) {
            StreamcoreClient.Builder builder = StreamcoreClient.builder(serverUrl, token);
            if (verbose) {
                builder.debug(line -> spec.commandLine().getErr().println(Table.clean(line)));
            }
            return builder.build();
        }

        Session open() {
            StreamcoreClient client = client(settings.url(url), settings.token(tokenFile));
            String slug = workspace != null ? workspace : settings.env().get("STREAMCORE_WORKSPACE");
            if (slug == null || slug.isBlank()) {
                List<Models.Membership> memberships = client.workspaces();
                if (memberships.size() != 1) {
                    throw CliException.usage("Choose a workspace with --workspace.");
                }
                slug = memberships.get(0).workspace().slug();
            }
            return new Session(client, slug);
        }

        /** Prints {@code value} as JSON, or the table when the output is a table. */
        void print(Object value, Runnable table) {
            if (output == Output.JSON) {
                spec.commandLine().getOut().println(StreamcoreClient.toJson(value));
            } else {
                table.run();
            }
        }
    }

    record Session(StreamcoreClient api, String ws) {

        /** A cluster given by id or by name. */
        String clusterId(String idOrName) {
            try {
                return UUID.fromString(idOrName).toString();
            } catch (IllegalArgumentException e) {
                return api.clusters(ws).stream().filter(c -> c.name().equals(idOrName)).map(Models.Cluster::id)
                        .findFirst().orElseThrow(() -> CliException.failed("No cluster named " + idOrName + "."));
            }
        }
    }

    /** Common to every command: the root's options and the output streams. */
    abstract static class Leaf implements Callable<Integer> {
        @Spec CommandSpec spec;

        Root root() {
            return (Root) spec.root().userObject();
        }

        java.io.PrintWriter out() {
            return spec.commandLine().getOut();
        }
    }

    /** A command group: run on its own it prints its usage. */
    abstract static class Group extends Leaf {
        @Override
        public Integer call() {
            spec.commandLine().usage(spec.commandLine().getErr());
            return Cli.EXIT_USAGE;
        }
    }

    @Command(name = "login", mixinStandardHelpOptions = true,
            description = "Check a token file against a server and remember both in ~/.config/streamcore/config (mode 0600).")
    static final class Login extends Leaf {
        @Override
        public Integer call() {
            Root root = root();
            if (root.url == null || root.tokenFile == null) {
                throw CliException.usage("login needs --url and --token-file.");
            }
            List<Models.Membership> memberships =
                    root.client(root.url, Settings.readToken(root.tokenFile)).workspaces();
            Path saved = root.settings.save(root.url, root.tokenFile);
            out().println("Saved " + saved + ".");
            for (Models.Membership m : memberships) {
                out().println("Workspace " + Table.clean(m.workspace().slug()) + ", role " + Table.clean(m.role()) + ".");
            }
            return Cli.EXIT_OK;
        }
    }

    @Command(name = "clusters", mixinStandardHelpOptions = true, description = "Kafka clusters.",
            subcommands = ClustersList.class)
    static final class Clusters extends Group {}

    @Command(name = "list", mixinStandardHelpOptions = true, description = "List clusters.")
    static final class ClustersList extends Leaf {
        @Override
        public Integer call() {
            Session s = root().open();
            List<Models.Cluster> clusters = s.api().clusters(s.ws());
            root().print(clusters, () -> {
                Table t = new Table("ID", "NAME", "BOOTSTRAP", "PROTOCOL", "SANDBOX");
                clusters.forEach(c -> t.row(c.id(), c.name(), c.bootstrapServers(), c.securityProtocol(), c.isSandbox()));
                t.print(out());
            });
            return Cli.EXIT_OK;
        }
    }

    /** The cluster argument shared by several commands. */
    static final class ClusterArg {
        @Parameters(index = "0", paramLabel = "CLUSTER", description = "Cluster id or name.")
        String cluster;
    }

    @Command(name = "topics", mixinStandardHelpOptions = true, description = "Topics of a cluster.",
            subcommands = {TopicsList.class, TopicsDescribe.class, TopicsCreate.class})
    static final class Topics extends Group {}

    @Command(name = "list", mixinStandardHelpOptions = true, description = "List topics.")
    static final class TopicsList extends Leaf {
        @Mixin ClusterArg arg;

        @Override
        public Integer call() {
            Session s = root().open();
            List<Models.TopicSummary> topics = s.api().topics(s.ws(), s.clusterId(arg.cluster));
            root().print(topics, () -> {
                Table t = new Table("TOPIC", "PARTITIONS", "REPLICAS", "MESSAGES", "INTERNAL", "DLQ");
                topics.forEach(x -> t.row(x.name(), x.partitionCount(), x.replicationFactor(), x.messageCount(),
                        x.internal(), x.dlq()));
                t.print(out());
            });
            return Cli.EXIT_OK;
        }
    }

    @Command(name = "describe", mixinStandardHelpOptions = true, description = "Partitions of one topic.")
    static final class TopicsDescribe extends Leaf {
        @Mixin ClusterArg arg;

        @Parameters(index = "1", paramLabel = "TOPIC")
        String topic;

        @Override
        public Integer call() {
            Session s = root().open();
            Models.TopicDetail detail = s.api().topic(s.ws(), s.clusterId(arg.cluster), topic);
            root().print(detail, () -> {
                out().println("Topic " + Table.clean(detail.name()) + " (dlq: " + Table.clean(String.valueOf(detail.dlq())) + ")");
                Table t = new Table("PARTITION", "LEADER", "REPLICAS", "IN_SYNC", "START", "END");
                detail.partitions().forEach(p -> t.row(p.partition(), p.leader(), p.replicas(), p.inSyncReplicas(),
                        p.startOffset(), p.endOffset()));
                t.print(out());
            });
            return Cli.EXIT_OK;
        }
    }

    @Command(name = "create", mixinStandardHelpOptions = true,
            description = "Create a topic on a sandbox cluster. On a production cluster, create it in the console.")
    static final class TopicsCreate extends Leaf {
        @Mixin ClusterArg arg;

        @Parameters(index = "1", paramLabel = "TOPIC")
        String topic;

        @Option(names = "--partitions", paramLabel = "N", defaultValue = "1",
                description = "Default: ${DEFAULT-VALUE}.") int partitions;
        @Option(names = "--replication-factor", paramLabel = "N", defaultValue = "1",
                description = "At most the number of brokers. Default: ${DEFAULT-VALUE}.") int replicationFactor;
        @Option(names = "--retention-ms", paramLabel = "MS", description = "-1 keeps records for ever.") Long retentionMs;
        @Option(names = "--cleanup-policy", paramLabel = "POLICY",
                description = "delete, compact or compact,delete.") String cleanupPolicy;

        @Override
        public Integer call() {
            Session s = root().open();
            Map<String, String> configs = new LinkedHashMap<>();
            if (retentionMs != null) {
                configs.put("retention.ms", retentionMs.toString());
            }
            if (cleanupPolicy != null) {
                configs.put("cleanup.policy", cleanupPolicy);
            }
            Models.TopicSummary created = s.api().createTopic(s.ws(), s.clusterId(arg.cluster),
                    new Models.TopicCreate(topic, partitions, replicationFactor, configs));
            root().print(created, () -> out().println("Created topic " + Table.clean(created.name()) + " ("
                    + created.partitionCount() + " partitions, replication factor " + created.replicationFactor() + ")."));
            return Cli.EXIT_OK;
        }
    }

    @Command(name = "groups", mixinStandardHelpOptions = true, description = "Consumer groups and lag.",
            subcommands = {GroupsList.class, GroupsLag.class})
    static final class Groups extends Group {}

    @Command(name = "list", mixinStandardHelpOptions = true, description = "List consumer groups with total lag.")
    static final class GroupsList extends Leaf {
        @Mixin ClusterArg arg;

        @Override
        public Integer call() {
            Session s = root().open();
            List<Models.GroupSummary> groups = s.api().consumerGroups(s.ws(), s.clusterId(arg.cluster));
            root().print(groups, () -> {
                Table t = new Table("GROUP", "STATE", "MEMBERS", "LAG");
                groups.forEach(g -> t.row(g.groupId(), g.state(), g.members(), g.totalLag()));
                t.print(out());
            });
            return Cli.EXIT_OK;
        }
    }

    @Command(name = "lag", mixinStandardHelpOptions = true, description = "Lag of one group per partition.")
    static final class GroupsLag extends Leaf {
        @Mixin ClusterArg arg;

        @Parameters(index = "1", paramLabel = "GROUP")
        String group;

        @Override
        public Integer call() {
            Session s = root().open();
            Models.GroupDetail detail = s.api().consumerGroup(s.ws(), s.clusterId(arg.cluster), group);
            root().print(detail, () -> {
                out().println("Group " + Table.clean(detail.groupId()) + ": " + Table.clean(detail.state())
                        + ", total lag " + detail.totalLag());
                Table t = new Table("TOPIC", "PARTITION", "COMMITTED", "END", "LAG", "MEMBER");
                detail.partitions().forEach(p -> t.row(p.topic(), p.partition(), p.committedOffset(), p.endOffset(),
                        p.lag(), p.memberId()));
                t.print(out());
            });
            return Cli.EXIT_OK;
        }
    }

    static void printReport(Leaf command, Models.DiagnosticReport report) {
        command.root().print(report, () -> {
            command.out().println("Report " + report.id() + ": " + report.status());
            if (report.error() != null) {
                command.out().println("Error: " + Table.clean(report.error()));
            }
            if (report.findings().isEmpty()) {
                command.out().println("No findings.");
                return;
            }
            Table t = new Table("SEVERITY", "RULE", "TITLE");
            report.findings().forEach(f -> t.row(f.severity(), f.ruleId(), f.title()));
            t.print(command.out());
        });
    }

    @Command(name = "diagnose", mixinStandardHelpOptions = true,
            description = "Start a diagnostic report on a cluster (needs the operator role).")
    static final class Diagnose extends Leaf {
        @Mixin ClusterArg arg;

        @Option(names = "--wait", description = "Wait for the report and print its findings.")
        boolean wait;

        @Option(names = "--timeout", paramLabel = "SECONDS", defaultValue = "120",
                description = "How long --wait waits (default: 120).")
        long timeoutSeconds;

        @Override
        public Integer call() throws InterruptedException {
            Session s = root().open();
            String cluster = s.clusterId(arg.cluster);
            Models.DiagnosticSummary started = s.api().startDiagnostics(s.ws(), cluster);
            if (!wait) {
                root().print(started, () -> out().println("Started report " + started.id() + " (" + started.status() + ")."));
                return Cli.EXIT_OK;
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(timeoutSeconds).toNanos();
            Models.DiagnosticReport report = s.api().diagnosticReport(s.ws(), cluster, started.id());
            while ("RUNNING".equals(report.status())) {
                if (System.nanoTime() - deadline > 0) {
                    throw CliException.failed("Report " + started.id() + " is still running after " + timeoutSeconds
                            + " s. Read it later with 'streamcore diagnostics get'.");
                }
                Thread.sleep(1000);
                report = s.api().diagnosticReport(s.ws(), cluster, started.id());
            }
            printReport(this, report);
            return "DONE".equals(report.status()) ? Cli.EXIT_OK : Cli.EXIT_API;
        }
    }

    @Command(name = "diagnostics", mixinStandardHelpOptions = true, description = "Diagnostic reports.",
            subcommands = DiagnosticsGet.class)
    static final class Diagnostics extends Group {}

    @Command(name = "get", mixinStandardHelpOptions = true, description = "Print one report.")
    static final class DiagnosticsGet extends Leaf {
        @Mixin ClusterArg arg;

        @Parameters(index = "1", paramLabel = "REPORT_ID")
        String report;

        @Override
        public Integer call() {
            Session s = root().open();
            printReport(this, s.api().diagnosticReport(s.ws(), s.clusterId(arg.cluster), report));
            return Cli.EXIT_OK;
        }
    }

    @Command(name = "replay", mixinStandardHelpOptions = true,
            description = "Replays: plan (a dry run), list, read, approve a sandbox replay, cancel.",
            subcommands = {ReplayPlan.class, ReplayList.class, ReplayGet.class, ReplayApprove.class, ReplayCancel.class})
    static final class Replay extends Group {}

    @Command(name = "plan", mixinStandardHelpOptions = true,
            description = "Plan a replay: counts what would be copied and writes nothing to Kafka. Approve a production plan in the console.")
    static final class ReplayPlan extends Leaf {
        @Option(names = "--source-cluster", required = true, paramLabel = "CLUSTER") String sourceCluster;
        @Option(names = "--source-topic", required = true, paramLabel = "TOPIC") String sourceTopic;
        @Option(names = "--partition", required = true) int partition;
        @Option(names = "--from", required = true, paramLabel = "OFFSET") long from;
        @Option(names = "--to", required = true, paramLabel = "OFFSET") long to;
        @Option(names = "--filter", paramLabel = "TEXT") String filter;
        @Option(names = "--target-cluster", required = true, paramLabel = "CLUSTER") String targetCluster;
        @Option(names = "--target-topic", required = true, paramLabel = "TOPIC") String targetTopic;
        @Option(names = "--target-partition", paramLabel = "N") Integer targetPartition;
        @Option(names = "--rate", paramLabel = "RECORDS_PER_SECOND") Integer rate;
        @Option(names = "--max-records", paramLabel = "N") Integer maxRecords;
        @Option(names = "--idempotency-key", paramLabel = "KEY",
                description = "Repeating a key returns the plan it created.") String idempotencyKey;

        @Override
        public Integer call() {
            Session s = root().open();
            Models.ReplayJob job = s.api().planReplay(s.ws(), new Models.ReplayCreate(
                    new Models.ReplaySource(s.clusterId(sourceCluster), sourceTopic, partition, from, to, filter),
                    new Models.ReplayTarget(s.clusterId(targetCluster), targetTopic, targetPartition),
                    new Models.ReplayOptions(null, null, null, rate, maxRecords)), idempotencyKey);
            root().print(job, () -> {
                out().println("Replay " + job.id() + ": " + job.status() + " (dry run; nothing was written)");
                out().println("Records " + job.plan().records() + ", bytes " + job.plan().bytes() + ", offsets "
                        + job.plan().firstOffset() + " to " + job.plan().lastOffset());
                out().println(job.plan().production()
                        ? "Production target: an admin must approve it in the console and type the topic name."
                        : "Sandbox target: approve it in the console or with 'streamcore replay approve " + job.id() + "'.");
            });
            return Cli.EXIT_OK;
        }
    }

    static void printReplay(Leaf command, Models.ReplayJob job) {
        command.root().print(job, () -> {
            command.out().println("Replay " + job.id() + ": " + Table.clean(job.status())
                    + (job.plan().production() ? " (production target)" : " (sandbox target)"));
            command.out().println("From " + Table.clean(job.source().topic()) + " partition " + job.source().partition()
                    + " offsets " + job.source().fromOffset() + " to " + job.source().toOffset() + " to "
                    + Table.clean(job.target().topic()));
            command.out().println("Records " + job.plan().records() + ", done " + job.recordsDone());
            if (job.error() != null) {
                command.out().println("Error: " + Table.clean(job.error()));
            }
        });
    }

    @Command(name = "list", mixinStandardHelpOptions = true, description = "List replays, newest first.")
    static final class ReplayList extends Leaf {
        @Option(names = "--state", paramLabel = "STATE",
                description = "planned, approved, running, succeeded, failed, cancelled, rejected or expired.")
        String state;

        @Override
        public Integer call() {
            Session s = root().open();
            List<Models.ReplayJob> jobs = s.api().replays(s.ws(), state == null ? null : state.toLowerCase(Locale.ROOT));
            root().print(jobs, () -> {
                Table t = new Table("ID", "STATE", "SOURCE", "TARGET", "RECORDS", "DONE");
                jobs.forEach(j -> t.row(j.id(), j.status(), j.source().topic(), j.target().topic(), j.plan().records(),
                        j.recordsDone()));
                t.print(out());
            });
            return Cli.EXIT_OK;
        }
    }

    /** The replay argument shared by get, approve and cancel. */
    static final class ReplayArg {
        @Parameters(index = "0", paramLabel = "REPLAY_ID")
        String id;
    }

    @Command(name = "get", mixinStandardHelpOptions = true, description = "Print one replay.")
    static final class ReplayGet extends Leaf {
        @Mixin ReplayArg arg;

        @Override
        public Integer call() {
            Session s = root().open();
            printReplay(this, s.api().replay(s.ws(), arg.id));
            return Cli.EXIT_OK;
        }
    }

    @Command(name = "approve", mixinStandardHelpOptions = true,
            description = "Approve a sandbox replay, which queues it to run. A production replay is approved in the console.")
    static final class ReplayApprove extends Leaf {
        @Mixin ReplayArg arg;

        @Override
        public Integer call() {
            Session s = root().open();
            boolean production = s.api().replay(s.ws(), arg.id).plan().production();
            try {
                printReplay(this, s.api().approveReplay(s.ws(), arg.id));
            } catch (StreamcoreApiException e) {
                // Refusing a production replay is the rule, not a bad token or role: exit 1 with the server's message.
                if (production && e.status() == 403) {
                    throw CliException.failed("Error 403: " + e.getMessage());
                }
                throw e;
            }
            return Cli.EXIT_OK;
        }
    }

    @Command(name = "cancel", mixinStandardHelpOptions = true, description = "Cancel an approved or running replay.")
    static final class ReplayCancel extends Leaf {
        private static final int CANCEL_POLLS = 20;
        private static final int CANCEL_POLL_MILLIS = 500;
        @Mixin ReplayArg arg;

        @Override
        public Integer call() {
            Session s = root().open();
            var job = s.api().cancelReplay(s.ws(), arg.id);
            // A running replay only takes the request; the worker stops it after the batch in progress.
            for (int i = 0; i < CANCEL_POLLS && "running".equals(job.status()); i++) {
                try {
                    Thread.sleep(CANCEL_POLL_MILLIS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                job = s.api().replay(s.ws(), arg.id);
            }
            printReplay(this, job);
            if ("running".equals(job.status())) {
                spec.commandLine().getErr().println("Cancel requested; the replay has not stopped yet.");
            }
            return Cli.EXIT_OK;
        }
    }
}
