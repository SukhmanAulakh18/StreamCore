package io.github.sukhmanaulakh18.streamcore.lab;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.kafka.clients.admin.Admin;

/**
 * Finds and removes what a crashed run left behind: {@code lab-<runId>-orders[-dlq]} topics, {@code lab_effects_*}
 * tables and Toxiproxy proxies named {@code lab-<runId>}. The age of a run comes from its run id (a UUIDv7 holds its
 * creation time) or, for a table, from the comment the lab put on it. Something whose age cannot be determined is
 * removed only when {@code olderThan} is zero.
 *
 * <p>{@link #cleanup} sweeps every run by age and is for an operator. Automatic recovery uses {@link #cleanupRun}, which
 * touches only the named run: the effects schema and Toxiproxy are shared, so an age of zero would also remove what
 * other runs are using.
 */
public final class LabCleanup {
    private static final Pattern CREATED = Pattern.compile("created=(\\S+)");

    private LabCleanup() {}

    public record Result(List<String> topics, List<String> tables, List<String> proxies, List<String> skipped,
            List<String> failures) {}

    public static Result cleanup(Target target, Duration olderThan, boolean dryRun, ProgressListener progress) {
        Instant cutoff = Instant.now().minus(olderThan);
        return remove(target, (run, created) -> old(created, cutoff, olderThan), dryRun, progress);
    }

    /** Removes what one run left behind (topics, consumer group, effects table, proxy) and nothing else. */
    public static Result cleanupRun(Target target, UUID runId, ProgressListener progress) {
        return remove(target, (run, created) -> runId.equals(run), false, progress);
    }

    /** {@code doomed} gets the run id of a leftover and its creation time, either of which may be null. */
    private static Result remove(Target target, BiPredicate<UUID, Instant> selected, boolean dryRun,
            ProgressListener progress) {
        ProgressListener out = progress == null ? ProgressListener.NONE : progress;
        List<String> topics = new ArrayList<>();
        List<String> tables = new ArrayList<>();
        List<String> proxies = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> failures = new ArrayList<>();

        try (Admin admin = Admin.create(KafkaOps.clientProperties(target))) {
            List<String> doomed = new ArrayList<>();
            List<UUID> groups = new ArrayList<>();
            for (String t : admin.listTopics().names().get(30, TimeUnit.SECONDS)) {
                UUID run = RunIds.fromTopic(t);
                if (run == null) {
                    continue;
                }
                if (selected.test(run, RunIds.createdAt(run))) {
                    doomed.add(t);
                    groups.add(run);
                } else {
                    skipped.add(t);
                }
            }
            if (!doomed.isEmpty() && !dryRun) {
                try {
                    for (UUID g : groups) {
                        try {
                            admin.deleteConsumerGroups(List.of(RunIds.groupId(g))).all().get(10, TimeUnit.SECONDS);
                        } catch (Exception ignored) {
                            // no group, or still has members
                        }
                    }
                    KafkaOps.deleteTopics(admin, doomed);
                } catch (Exception e) {
                    failures.add("topics: " + e.getMessage());
                }
            }
            topics.addAll(doomed);
        } catch (Exception e) {
            throw new LabException("Cannot list or delete topics: " + e.getMessage(), e);
        }

        Properties p = new Properties();
        p.setProperty("user", target.jdbcUser());
        p.setProperty("password", target.jdbcPassword());
        try (Connection c = DriverManager.getConnection(target.jdbcUrl(), p); Statement st = c.createStatement()) {
            List<String> names = new ArrayList<>();
            try (ResultSet rs = st.executeQuery("select table_name from information_schema.tables"
                    + " where table_name like 'lab\\_effects\\_%' and table_schema = current_schema()")) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
            for (String name : names) {
                UUID run = RunIds.fromTable(name);
                if (run == null) {
                    continue;
                }
                Instant created = RunIds.createdAt(run);
                if (created == null) {
                    try (ResultSet rs = st.executeQuery("select obj_description('" + name + "'::regclass)")) {
                        if (rs.next() && rs.getString(1) != null) {
                            Matcher m = CREATED.matcher(rs.getString(1));
                            if (m.find()) {
                                created = Instant.parse(m.group(1));
                            }
                        }
                    }
                }
                if (selected.test(run, created)) {
                    if (!dryRun) {
                        st.execute("drop table if exists " + name);
                    }
                    tables.add(name);
                } else {
                    skipped.add(name);
                }
            }
        } catch (SQLException e) {
            failures.add("tables: " + e.getMessage());
        }

        if (target.toxiproxy() != null) {
            try {
                ToxiproxyClient t = new ToxiproxyClient(target.toxiproxy().apiUrl());
                for (String name : t.proxyNames()) {
                    UUID run = name.startsWith("lab-") ? uuid(name.substring(4)) : null;
                    if (name.startsWith("lab-") && selected.test(run, run == null ? null : RunIds.createdAt(run))) {
                        if (!dryRun) {
                            t.deleteProxy(name);
                        }
                        proxies.add(name);
                    }
                }
            } catch (LabException e) {
                failures.add("toxiproxy: " + e.getMessage());
            }
        }
        out.onProgress("cleanup", (dryRun ? "would delete " : "deleted ") + topics.size() + " topics, "
                + tables.size() + " tables, " + proxies.size() + " proxies");
        return new Result(topics, tables, proxies, skipped, failures);
    }

    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean old(Instant created, Instant cutoff, Duration olderThan) {
        return created == null ? olderThan.isZero() : !created.isAfter(cutoff);
    }
}
