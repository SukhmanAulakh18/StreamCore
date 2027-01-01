package io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset;

import io.github.sukhmanaulakh18.streamcore.controlplane.approval.ApprovalRules;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.Cluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.SessionRunner;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.TopicService;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.Create;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.Created;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.OffsetReset;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.PartitionPlan;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.Plan;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.Status;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.Target;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.ModelOrigin;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Cursors;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Paging;
import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.WebhookEvents;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceSettingsService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.FencedMemberEpochException;
import org.apache.kafka.common.errors.GroupNotEmptyException;
import org.apache.kafka.common.errors.RebalanceInProgressException;
import org.apache.kafka.common.errors.UnknownMemberIdException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Offset reset requests (ADR-0038): plan, approve (which applies), reject and cancel, with the replay flow's checks.
 * Every transition is audited in the same transaction as the change.
 */
@Service
public class OffsetResetService {

    static final String OFFSETS_CHANGED = "The group's offsets changed since this plan; make a new request.";
    static final String RANGE_CHANGED = "A partition no longer holds the planned offset; make a new request.";
    static final int MAX_REASON = 500;
    private static final int MAX_GROUP = 255;
    /** An apply takes seconds at most (the Kafka client's API timeout); one still approved after this was lost. */
    private static final Duration STUCK_AFTER = Duration.ofMinutes(10);

    private static final Logger log = LoggerFactory.getLogger(OffsetResetService.class);

    private final ClusterService clusters;
    private final OffsetResetRepository repository;
    private final SessionRunner runner;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final WebhookEvents webhooks;
    private final WorkspaceSettingsService settings;
    private final StreamcoreProperties properties;
    private final ApprovalRules approvals;
    private final Clock clock;

    public OffsetResetService(ClusterService clusters, OffsetResetRepository repository, SessionRunner runner,
            WorkspaceTx tx, AuditLog audit, WebhookEvents webhooks, WorkspaceSettingsService settings,
            StreamcoreProperties properties, ApprovalRules approvals, Clock clock) {
        this.clusters = clusters;
        this.repository = repository;
        this.runner = runner;
        this.tx = tx;
        this.audit = audit;
        this.webhooks = webhooks;
        this.settings = settings;
        this.properties = properties;
        this.approvals = approvals;
        this.clock = clock;
    }

    // ---- create -----------------------------------------------------------------------------------------------

    /** {@code origin} is null unless a model proposed the reset. */
    public Created create(WorkspaceContext ctx, String idempotencyKey, Create body, ModelOrigin origin) {
        UUID ws = ctx.id();
        ApprovalRules.requireIdempotencyKey(idempotencyKey);
        // A repeated key returns the request it created, whatever the body says now.
        Optional<OffsetReset> existing = tx.inWorkspace(ws, () -> repository.findByKey(ws, idempotencyKey));
        if (existing.isPresent()) {
            return new Created(existing.get(), true);
        }
        Validated v = validate(body);
        Cluster cluster = clusters.get(ws, v.clusterId().toString());
        Plan plan = runner.run(ws, cluster.id().toString(), session -> OffsetResetPlanner.plan(
                session, v.group(), v.topic(), v.partitions(), v.target(), !cluster.isSandbox()));

        Instant now = now();
        OffsetReset reset = new OffsetReset(UUID.randomUUID(), Status.PENDING, cluster.id(), null, v.group(), v.topic(),
                v.target(), v.reason(), plan, null, null, now, now, now.plus(properties.replay().approvalWindow()), null,
                origin != null, origin == null ? null : origin.reportId());
        UUID requestedBy = approvals.userOf(ws, ctx.caller());
        boolean needsSecondApprover = plan.production() && settings.requiresSecondApprover(ws);
        try {
            OffsetReset created = tx.inWorkspace(ws, () -> {
                if (!repository.holdCluster(ws, cluster.id())) {
                    throw ApiException.notFound("Cluster");
                }
                repository.insert(ws, idempotencyKey, reset, requestedBy);
                if (origin != null) {
                    origin.link().accept(reset.id());
                }
                OffsetReset stored = repository.find(ws, reset.id()).orElseThrow();
                audit.append(ws, "offset_reset.requested", reset.id().toString(), details(stored));
                if (needsSecondApprover) {
                    webhooks.offsetResetApprovalNeeded(ws, reset.id(), cluster.id(), v.group(), v.topic());
                }
                return stored;
            });
            log.info("Requested offset reset {} ({} partitions)", created.id(), plan.partitions().size());
            return new Created(created, false);
        } catch (DuplicateKeyException e) {
            // A concurrent request with the same key won.
            return new Created(tx.inWorkspace(ws, () -> repository.findByKey(ws, idempotencyKey)).orElseThrow(), true);
        }
    }

    private record Validated(
            UUID clusterId, String group, String topic, List<Integer> partitions, Target target, String reason) {}

    private static Validated validate(Create body) {
        if (body == null) {
            throw ApiException.validation("clusterId", "Is required.");
        }
        List<ApiException.FieldError> errors = new ArrayList<>();
        UUID clusterId = null;
        try {
            clusterId = UUID.fromString(body.clusterId() == null ? "" : body.clusterId());
        } catch (IllegalArgumentException e) {
            errors.add(new ApiException.FieldError("clusterId", "Is required and must be a UUID."));
        }
        String group = body.group();
        if (group == null || group.isEmpty() || group.length() > MAX_GROUP || !plainText(group)) {
            errors.add(new ApiException.FieldError("group", "Is required, at most " + MAX_GROUP + " characters."));
        }
        if (body.topic() == null || !TopicService.TOPIC_NAME.matcher(body.topic()).matches()) {
            errors.add(new ApiException.FieldError("topic", "Is required and must match [A-Za-z0-9._-]{1,249}."));
        }
        List<Integer> partitions = body.partitions() == null ? List.of() : body.partitions();
        if (partitions.stream().anyMatch(p -> p == null || p < 0)) {
            errors.add(new ApiException.FieldError("partitions", "Each must be 0 or greater."));
        }
        String reason = body.reason() == null ? "" : body.reason().strip();
        if (reason.isEmpty() || reason.length() > MAX_REASON || !plainText(reason)) {
            errors.add(new ApiException.FieldError("reason",
                    "Is required: 1 to " + MAX_REASON + " characters of plain text."));
        }
        Target target = target(body.target(), errors);
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        return new Validated(clusterId, group, body.topic(), partitions, target, reason);
    }

    /** No control or invisible formatting characters (bidi overrides). */
    private static boolean plainText(String text) {
        return text.codePoints().noneMatch(c -> {
            int type = Character.getType(c);
            return type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE;
        });
    }

    /** The target with only the field of its kind; adds to {@code errors} when it is unusable. */
    private static Target target(Target t, List<ApiException.FieldError> errors) {
        String kind = t == null || t.kind() == null ? "" : t.kind();
        switch (kind) {
            case OffsetResetDtos.EARLIEST, OffsetResetDtos.LATEST -> {
                return new Target(kind, null, null, null);
            }
            case OffsetResetDtos.TIMESTAMP -> {
                try {
                    Instant at = Instant.parse(t.timestamp() == null ? "" : t.timestamp());
                    if (!at.isBefore(Instant.EPOCH)) {
                        return new Target(kind, at.toString(), null, null);
                    }
                } catch (DateTimeParseException e) {
                    // reported below
                }
                errors.add(new ApiException.FieldError("target.timestamp",
                        "Must be an ISO 8601 time such as 2027-01-01T12:00:00Z."));
            }
            case OffsetResetDtos.OFFSET -> {
                if (t.offsets() != null && !t.offsets().isEmpty() && t.offsets().entrySet().stream()
                        .allMatch(e -> e.getKey() >= 0 && e.getValue() != null && e.getValue() >= 0)) {
                    return new Target(kind, null, new TreeMap<>(t.offsets()), null);
                }
                errors.add(new ApiException.FieldError("target.offsets",
                        "Must map partitions to offsets of 0 or greater."));
            }
            case OffsetResetDtos.SHIFT -> {
                if (t.shift() != null && t.shift() != 0) {
                    return new Target(kind, null, null, t.shift());
                }
                errors.add(new ApiException.FieldError("target.shift", "Is required and must not be 0."));
            }
            default -> errors.add(new ApiException.FieldError("target.kind",
                    "Must be one of earliest, latest, timestamp, offset, shift."));
        }
        return null;
    }

    // ---- read -------------------------------------------------------------------------------------------------

    public OffsetReset get(UUID ws, String resetId) {
        UUID id;
        try {
            id = UUID.fromString(resetId);
        } catch (IllegalArgumentException e) {
            throw ApiException.notFound("Offset reset");
        }
        return tx.inWorkspace(ws, () -> repository.find(ws, id))
                .orElseThrow(() -> ApiException.notFound("Offset reset"));
    }

    public Paging.Page<OffsetReset> list(UUID ws, Integer limitParam, String cursor, String status) {
        int limit = Paging.limit(limitParam);
        if (status != null && !Status.ALL.contains(status)) {
            throw ApiException.validation("status", "Must be one of " + String.join(", ", Status.ALL) + ".");
        }
        Cursors.Keyset after = cursor == null ? null : Cursors.decodeKeyset(cursor);
        List<OffsetReset> rows = tx.inWorkspace(ws, () -> repository.page(
                ws, status, after == null ? null : after.createdAt(), after == null ? null : after.id(), limit + 1));
        if (rows.size() <= limit) {
            return new Paging.Page<>(rows, null);
        }
        OffsetReset last = rows.get(limit - 1);
        return new Paging.Page<>(new ArrayList<>(rows.subList(0, limit)),
                Cursors.encodeKeyset(last.createdAt(), last.id()));
    }

    // ---- approve ----------------------------------------------------------------------------------------------

    /**
     * Approves and applies. Refused, leaving the request pending, when the group's offsets no longer match the plan;
     * failed, with nothing changed, when the group has members or Kafka refuses.
     */
    public OffsetReset approve(WorkspaceContext ctx, String resetId, String confirmGroup) {
        UUID ws = ctx.id();
        OffsetReset reset = get(ws, resetId);
        requirePending(ws, reset, "approved");
        Cluster cluster;
        try {
            cluster = clusters.get(ws, reset.clusterId().toString());
        } catch (ApiException e) {
            throw ApiException.conflict("The cluster no longer exists.");
        }
        boolean production = reset.plan().production() || !cluster.isSandbox();
        if (production) {
            ApprovalRules.requireProductionApprover(ctx, "offset reset", "the cluster is not a sandbox",
                    "confirmGroup", reset.group(), "the consumer group's name", confirmGroup);
        }
        UUID approver = approvals.userOf(ws, ctx.caller());
        approvals.requireSecondApprover(ws, "offset reset", production, approver, reset.requestedBy().id(),
                reset.proposedByModel());

        // The approver approves what they saw: a plan that no longer holds is refused and stays pending.
        try {
            runner.run(ws, cluster.id().toString(), session -> {
                String stale = stale(session, reset);
                if (stale != null) {
                    throw ApiException.conflict(stale);
                }
                return null;
            });
        } catch (KafkaException e) {
            // The apply below meets the same error and records it.
            log.debug("Offset reset {} could not be checked", reset.id(), e);
        }

        Instant now = now();
        tx.inWorkspace(ws, () -> {
            if (!repository.approve(ws, reset.id(), approver, now)) {
                throw ApiException.conflict("The offset reset is no longer pending.");
            }
            Map<String, Object> d = details(repository.find(ws, reset.id()).orElseThrow());
            d.put("production", production);
            audit.append(ws, "offset_reset.approved", reset.id().toString(), d);
        });
        String error = apply(ws, cluster, reset);
        return finish(ws, reset.id(), error == null ? Status.APPLIED : Status.FAILED, error, null);
    }

    /** Why the plan no longer holds, or null. */
    private static String stale(KafkaSession session, OffsetReset reset) {
        var topic = session.describeTopics(List.of(reset.topic()));
        if (topic.isEmpty()) {
            return "The topic no longer exists; make a new request.";
        }
        var partitions = topic.get(0).partitions();
        Map<TopicPartition, Long> committed = OffsetResetPlanner.committed(session, reset.group());
        for (PartitionPlan p : reset.plan().partitions()) {
            Long current = committed.get(new TopicPartition(reset.topic(), p.partition()));
            if (current == null ? p.currentOffset() != null : !current.equals(p.currentOffset())) {
                return OFFSETS_CHANGED;
            }
            if (partitions.stream().noneMatch(x -> x.partition() == p.partition()
                    && p.newOffset() >= x.startOffset() && p.newOffset() <= x.endOffset())) {
                return RANGE_CHANGED;
            }
        }
        return null;
    }

    /** Writes the planned offsets if the group is still as planned and empty; returns why not, or null. */
    private String apply(UUID ws, Cluster cluster, OffsetReset reset) {
        try {
            return runner.run(ws, cluster.id().toString(), session -> {
                var group = session.describeGroups(List.of(reset.group())).get(reset.group());
                if (group == null) {
                    return "The consumer group no longer exists.";
                }
                if (!group.members().isEmpty()) {
                    return "The group has " + group.members().size() + " active members; stop them first.";
                }
                String stale = stale(session, reset);
                if (stale != null) {
                    return stale;
                }
                Map<TopicPartition, Long> offsets = new LinkedHashMap<>();
                reset.plan().partitions().forEach(
                        p -> offsets.put(new TopicPartition(reset.topic(), p.partition()), p.newOffset()));
                session.alterCommittedOffsets(reset.group(), offsets);
                return null;
            });
        } catch (UnknownMemberIdException | GroupNotEmptyException | RebalanceInProgressException
                | FencedMemberEpochException e) {
            return "The group has active members; stop them first.";
        } catch (ApiException e) {
            return e.getMessage();
        } catch (RuntimeException e) {
            // The class says what went wrong (not authorised, timed out); the message may name hosts.
            log.warn("Offset reset {} failed", reset.id(), e);
            return "Kafka refused the reset or could not be reached (" + e.getClass().getSimpleName()
                    + "). Check the cluster credentials' permissions and the group's offsets.";
        }
    }

    private OffsetReset finish(UUID ws, UUID id, String status, String error, AuditActor actor) {
        Instant now = now();
        return tx.inWorkspace(ws, () -> {
            boolean changed = repository.finish(ws, id, status, error, now);
            OffsetReset updated = repository.find(ws, id).orElseThrow();
            if (changed) {
                String action = "offset_reset." + status;
                if (actor == null) {
                    audit.append(ws, action, id.toString(), details(updated));
                } else {
                    audit.append(ws, actor, action, id.toString(), details(updated));
                }
                log.info("Offset reset {} {}", id, status);
            }
            return updated;
        });
    }

    // ---- reject, cancel, expiry -------------------------------------------------------------------------------

    public OffsetReset reject(WorkspaceContext ctx, String resetId) {
        return close(ctx, resetId, Status.REJECTED);
    }

    public OffsetReset cancel(WorkspaceContext ctx, String resetId) {
        return close(ctx, resetId, Status.CANCELLED);
    }

    private OffsetReset close(WorkspaceContext ctx, String resetId, String status) {
        UUID ws = ctx.id();
        OffsetReset reset = get(ws, resetId);
        requirePending(ws, reset, status);
        Instant now = now();
        return tx.inWorkspace(ws, () -> {
            if (!repository.close(ws, reset.id(), status, now)) {
                throw ApiException.conflict("The offset reset is no longer pending.");
            }
            OffsetReset updated = repository.find(ws, reset.id()).orElseThrow();
            audit.append(ws, "offset_reset." + status, reset.id().toString(), details(updated));
            return updated;
        });
    }

    /** 409 unless pending and not expired; an overdue pending request is marked expired first. */
    private void requirePending(UUID ws, OffsetReset reset, String verb) {
        if (!Status.PENDING.equals(reset.status())) {
            throw ApiException.conflict("Only a pending offset reset can be " + verb + "; this one is " + reset.status()
                    + ".");
        }
        if (!reset.expiresAt().isAfter(Instant.now(clock))) {
            expire(ws, reset.id());
            throw ApiException.conflict("The offset reset expired (it was not approved within "
                    + properties.replay().approvalWindow().toHours() + " hours). Make a new request.");
        }
    }

    private void expire(UUID ws, UUID id) {
        Instant now = now();
        tx.inWorkspace(ws, () -> {
            if (repository.expire(ws, id, now)) {
                audit.append(ws, AuditActor.system("replay-worker"), "offset_reset.expired", id.toString(),
                        details(repository.find(ws, id).orElseThrow()));
            }
        });
    }

    /**
     * The scheduled sweep: expires overdue pending requests, and fails ones whose apply was lost (the process stopped
     * between approval and the outcome). Returns how many were found.
     */
    @Scheduled(fixedDelayString = "${streamcore.replay.sweep-interval:1m}")
    public int expireStale() {
        Instant now = Instant.now(clock);
        var overdue = tx.asReplayWorker(() -> repository.overdue(now, now.minus(STUCK_AFTER), 100));
        for (var c : overdue) {
            expire(c.workspaceId(), c.id());
            finish(c.workspaceId(), c.id(), Status.FAILED,
                    "StreamCore stopped while applying the reset; check the group's offsets.",
                    AuditActor.system("replay-worker"));
        }
        return overdue.size();
    }

    private Instant now() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    }

    // ---- audit ------------------------------------------------------------------------------------------------

    /** Names, counts and people. */
    static Map<String, Object> details(OffsetReset r) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("cluster", r.clusterId().toString());
        d.put("group", r.group());
        d.put("topic", r.topic());
        d.put("partitions", r.plan().partitions().size());
        d.put("target", r.target().kind());
        d.put("skipped", r.plan().skipped());
        d.put("reread", r.plan().reread());
        d.put("production", r.plan().production());
        if (r.proposedByModel()) {
            d.put("proposedByModel", true);
            d.put("reportId", r.proposalReportId().toString());
        }
        d.put("requestedBy", r.requestedBy().email());
        if (r.approvedBy() != null) {
            d.put("approvedBy", r.approvedBy().email());
        }
        if (r.error() != null) {
            d.put("error", r.error());
        }
        return d;
    }
}
