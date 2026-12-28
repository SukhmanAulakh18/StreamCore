package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.Cluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.TopicSummary;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.TopicCreator;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.kafka.common.errors.AuthorizationException;
import org.apache.kafka.common.errors.InvalidConfigurationException;
import org.apache.kafka.common.errors.InvalidPartitionsException;
import org.apache.kafka.common.errors.InvalidReplicationFactorException;
import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.errors.PolicyViolationException;
import org.apache.kafka.common.errors.TopicExistsException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Creates a topic under the rules of ADR-0032. */
@Service
public class TopicCreationService {

    private static final Logger log = LoggerFactory.getLogger(TopicCreationService.class);
    private static final Set<String> CONFIGS = Set.of("retention.ms", "cleanup.policy");
    private static final Set<String> CLEANUP = Set.of("delete", "compact", "compact,delete", "delete,compact");
    private static final Duration WINDOW = Duration.ofMinutes(1);

    public record Request(String name, Integer partitions, Integer replicationFactor, Map<String, String> configs,
            String confirmTopic) {}

    private record Window(Instant start, int count) {}

    private final SessionRunner runner;
    private final ClusterService clusters;
    private final TopicCreator creator;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final Clock clock;
    private final int maxPartitions;
    private final int perMinute;
    // shortcut: per instance, like the MCP limiter; a multi-instance deployment needs a shared one
    private final Map<UUID, Window> windows = new ConcurrentHashMap<>();

    public TopicCreationService(SessionRunner runner, ClusterService clusters, TopicCreator creator, WorkspaceTx tx,
            AuditLog audit, Clock clock, @Value("${streamcore.topics.max-partitions:100}") int maxPartitions,
            @Value("${streamcore.topics.creations-per-minute:10}") int perMinute) {
        if (maxPartitions < 1 || perMinute < 1) {
            throw new IllegalArgumentException("streamcore.topics limits must be at least 1");
        }
        this.runner = runner;
        this.clusters = clusters;
        this.creator = creator;
        this.tx = tx;
        this.audit = audit;
        this.clock = clock;
        this.maxPartitions = maxPartitions;
        this.perMinute = perMinute;
    }

    public TopicSummary create(WorkspaceContext ctx, String clusterId, Request request) {
        UUID ws = ctx.id();
        Cluster cluster = clusters.get(ws, clusterId);
        boolean production = !cluster.isSandbox();
        if (production) {
            if (!(ctx.caller() instanceof Caller.User)) {
                throw ApiException.forbidden("A topic cannot be created on a production cluster (not a sandbox) with an"
                        + " access token or an API key; an admin creates it in the console.");
            }
            if (!ctx.role().atLeast(Role.ADMIN)) {
                throw ApiException.forbidden("Creating a topic on a production cluster (not a sandbox) needs an admin.");
            }
        }
        Map<String, String> configs = validate(request);
        String name = request.name();
        int partitions = request.partitions();
        int replication = request.replicationFactor();
        if (production && !name.equals(request.confirmTopic())) {
            throw ApiException.forbidden("A production cluster needs confirmTopic equal to the new topic's name.");
        }
        limit(ws);
        int brokers = runner.run(ws, clusterId, s -> s.describeCluster(5000).brokerCount());
        if (replication > brokers) {
            throw ApiException.validation("replicationFactor", "Must be at most " + brokers
                    + ", the number of brokers in the cluster.");
        }
        try {
            creator.create(clusters.connection(ws, clusterId), name, partitions, (short) replication, configs);
        } catch (TopicExistsException e) {
            throw ApiException.conflict("A topic with this name already exists on the cluster.");
        } catch (InvalidTopicException e) {
            throw ApiException.validation("name", "Kafka refused this name; it may collide with a topic that differs"
                    + " only in '.' and '_'.");
        } catch (InvalidReplicationFactorException e) {
            throw ApiException.validation("replicationFactor", "Kafka has too few brokers available for this.");
        } catch (AuthorizationException e) {
            throw ApiException.forbidden("The cluster's credentials are not allowed to create topics.");
        } catch (InvalidPartitionsException | InvalidConfigurationException | PolicyViolationException e) {
            throw ApiException.unprocessable("The cluster refused these settings (" + e.getClass().getSimpleName() + ").");
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("clusterId", cluster.id().toString());
        details.put("partitions", partitions);
        details.put("replicationFactor", replication);
        details.put("configs", configs);
        details.put("production", production);
        try {
            tx.inWorkspace(ws, () -> audit.append(ws, "topic.created", name, details));
        } catch (RuntimeException e) {
            log.error("Topic {} was created on cluster {} but could not be audited", name, cluster.id(), e);
            throw e;
        }
        return new TopicSummary(name, partitions, replication, false, 0L, DlqRules.status(name, null));
    }

    private Map<String, String> validate(Request request) {
        List<ApiException.FieldError> errors = new ArrayList<>();
        String name = request.name();
        if (name == null || !TopicService.TOPIC_NAME.matcher(name).matches() || name.equals(".") || name.equals("..")) {
            errors.add(new ApiException.FieldError("name",
                    "Must be 1 to 249 characters: letters, digits, '.', '_' and '-'."));
        } else if (name.startsWith("__")) {
            errors.add(new ApiException.FieldError("name", "Names starting with '__' are Kafka's own."));
        }
        if (request.partitions() == null || request.partitions() < 1 || request.partitions() > maxPartitions) {
            errors.add(new ApiException.FieldError("partitions", "Must be 1 to " + maxPartitions + "."));
        }
        if (request.replicationFactor() == null || request.replicationFactor() < 1
                || request.replicationFactor() > Short.MAX_VALUE) {
            errors.add(new ApiException.FieldError("replicationFactor", "Must be at least 1."));
        }
        Map<String, String> configs = new LinkedHashMap<>();
        if (request.configs() != null) {
            request.configs().forEach((key, value) -> {
                if (!CONFIGS.contains(key)) {
                    errors.add(new ApiException.FieldError("configs",
                            "Only retention.ms and cleanup.policy can be set."));
                } else if (key.equals("retention.ms") && !retention(value)) {
                    errors.add(new ApiException.FieldError("configs.retention.ms",
                            "Must be -1 (keep for ever) or a positive number of milliseconds."));
                } else if (key.equals("cleanup.policy") && (value == null || !CLEANUP.contains(value))) {
                    errors.add(new ApiException.FieldError("configs.cleanup.policy",
                            "Must be delete, compact or compact,delete."));
                } else {
                    configs.put(key, value);
                }
            });
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        return configs;
    }

    private static boolean retention(String value) {
        return value != null && value.matches("-1|[1-9][0-9]{0,17}");
    }

    private void limit(UUID ws) {
        Instant now = clock.instant();
        Window window = windows.compute(ws, (id, old) -> old == null || !now.isBefore(old.start().plus(WINDOW))
                ? new Window(now, 1) : new Window(old.start(), Math.min(old.count(), perMinute) + 1));
        if (window.count() > perMinute) {
            throw ApiException.tooManyRequests(Math.max(1, Duration.between(now, window.start().plus(WINDOW)).toSeconds()));
        }
    }
}
