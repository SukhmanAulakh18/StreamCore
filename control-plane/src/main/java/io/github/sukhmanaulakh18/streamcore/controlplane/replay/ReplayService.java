package io.github.sukhmanaulakh18.streamcore.controlplane.replay;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.Cluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Event;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.SessionRunner;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.TopicService;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.PartitionMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Create;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Created;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Job;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.ModelOrigin;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Options;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Plan;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Source;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Status;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Target;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayRepository.Candidate;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayRepository.Stored;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Cursors;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Paging;
import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.WebhookEvents;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceSettingsService;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Replay requests (ADR-0019): plan (a dry run that writes nothing), approve, reject and cancel. Execution is the
 * {@link ReplayWorker}'s. Every transition is audited in the same transaction as the change.
 */
@Service
public class ReplayService {

    private static final Logger log = LoggerFactory.getLogger(ReplayService.class);
    private static final int KEY_MIN = 8;
    private static final int KEY_MAX = 100;
    static final int MAX_FILTER = 200;

    private final ClusterService clusters;
    private final ReplayRepository repository;
    private final ReplayPlanner planner;
    private final SessionRunner runner;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final WebhookEvents webhooks;
    private final WorkspaceSettingsService settings;
    private final StreamcoreProperties properties;
    private final Clock clock;

    public ReplayService(ClusterService clusters, ReplayRepository repository, ReplayPlanner planner, SessionRunner runner,
            WorkspaceTx tx, AuditLog audit, WorkspaceSettingsService settings, StreamcoreProperties properties,
            Clock clock, WebhookEvents webhooks) {
        this.webhooks = webhooks;
        this.clusters = clusters;
        this.repository = repository;
        this.planner = planner;
        this.runner = runner;
        this.tx = tx;
        this.audit = audit;
        this.settings = settings;
        this.properties = properties;
        this.clock = clock;
    }

    // ---- create (dry run) -------------------------------------------------------------------------------------

    public Created create(WorkspaceContext ctx, String idempotencyKey, Create body) {
        return create(ctx, idempotencyKey, body, null);
    }

    /** As {@link #create(WorkspaceContext, String, Create)}; {@code origin} is null unless a model proposed it. */
    public Created create(WorkspaceContext ctx, String idempotencyKey, Create body, ModelOrigin origin) {
        UUID ws = ctx.id();
        if (idempotencyKey == null || idempotencyKey.length() < KEY_MIN || idempotencyKey.length() > KEY_MAX) {
            throw ApiException.validation("Idempotency-Key", "Is required and must be " + KEY_MIN + " to " + KEY_MAX
                    + " characters.");
        }
        // A repeated key returns the job it created, whatever the body says now.
        Optional<Stored> existing = tx.inWorkspace(ws, () -> repository.findByKey(ws, idempotencyKey));
        if (existing.isPresent()) {
            return new Created(existing.get().job(), true);
        }
        Validated v = validate(body);
        // The plan's record count would answer what a filter asks of hidden content (ADR-0026).
        if (v.source().filter() != null && !settings.payloadsVisible(ctx)) {
            throw ApiException.forbidden("Filtering by content needs a role that may see payloads in this workspace.");
        }
        Cluster sourceCluster = clusters.get(ws, v.source().clusterId().toString());
        Cluster targetCluster = clusters.get(ws, v.target().clusterId().toString());
        if (v.source().clusterId().equals(v.target().clusterId()) && v.source().topic().equals(v.target().topic())) {
            throw ApiException.unprocessable("The source and the target are the same topic on the same cluster.");
        }
        runner.run(ws, targetCluster.id().toString(), session -> {
            List<TopicMetadata> found = session.describeTopics(List.of(v.target().topic()));
            if (found.isEmpty()) {
                throw ApiException.notFound("Target topic");
            }
            Integer partition = v.target().partition();
            if (partition != null && found.get(0).partitions().stream().noneMatch(p -> p.partition() == partition)) {
                throw ApiException.validation("target.partition", "Partition does not exist.");
            }
            return null;
        });
        Plan plan = runner.run(ws, sourceCluster.id().toString(),
                session -> planner.plan(session, v.source(), v.options(), !targetCluster.isSandbox()));

        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Job job = new Job(UUID.randomUUID(), Status.PLANNED, v.source(), v.target(), v.options(), plan, 0, null,
                null, null, now, now, now.plus(properties.replay().approvalWindow()), null,
                origin != null, origin == null ? null : origin.reportId());
        UUID requestedBy = requester(ws, ctx.caller());
        // As in approve: a production replay in a workspace that wants a second admin (ADR-0026).
        boolean needsSecondApprover =
                (plan.production() || !targetCluster.isSandbox()) && settings.requiresSecondApprover(ws);
        try {
            Job created = tx.inWorkspace(ws, () -> {
                if (!repository.holdClusters(ws, job.source().clusterId(), job.target().clusterId())) {
                    throw ApiException.notFound("Cluster");
                }
                repository.insert(ws, idempotencyKey, job, requestedBy);
                if (origin != null) {
                    origin.link().accept(job.id());
                }
                Job stored = repository.find(ws, job.id()).orElseThrow().job();
                audit.append(ws, "replay.planned", job.id().toString(), details(stored));
                if (needsSecondApprover) {
                    webhooks.replayApprovalNeeded(ws, job.id(), v.target().clusterId(), v.source().topic(),
                            v.target().topic(), plan.records());
                }
                return stored;
            });
            log.info("Planned replay {} ({} records)", created.id(), plan.records());
            return new Created(created, false);
        } catch (DuplicateKeyException e) {
            // A concurrent request with the same key won.
            return new Created(tx.inWorkspace(ws, () -> repository.findByKey(ws, idempotencyKey)).orElseThrow().job(), true);
        }
    }

    private UUID requester(UUID ws, Caller caller) {
        return switch (caller) {
            case Caller.User u -> u.id();
            case Caller.Token t -> t.userId();
            case Caller.Key k -> tx.inWorkspace(ws, () -> repository.keyCreator(ws, k.id()))
                    .orElseThrow(ApiException::unauthorized);
        };
    }

    /** The request with defaults filled in. Cluster ids stay unchecked here. */
    private record Validated(Source source, Target target, Options options) {}

    private static Validated validate(Create body) {
        List<ApiException.FieldError> errors = new ArrayList<>();
        if (body == null || body.source() == null) {
            errors.add(new ApiException.FieldError("source", "Is required."));
        }
        if (body == null || body.target() == null) {
            errors.add(new ApiException.FieldError("target", "Is required."));
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        var s = body.source();
        var t = body.target();
        UUID sourceCluster = uuid(s.clusterId(), "source.clusterId", errors);
        UUID targetCluster = uuid(t.clusterId(), "target.clusterId", errors);
        topic(s.topic(), "source.topic", errors);
        topic(t.topic(), "target.topic", errors);
        if (s.partition() == null || s.partition() < 0) {
            errors.add(new ApiException.FieldError("source.partition", "Is required and must be 0 or greater."));
        }
        if (s.fromOffset() == null || s.fromOffset() < 0) {
            errors.add(new ApiException.FieldError("source.fromOffset", "Is required and must be 0 or greater."));
        }
        if (s.toOffset() == null || s.toOffset() < 0) {
            errors.add(new ApiException.FieldError("source.toOffset", "Is required and must be 0 or greater."));
        } else if (s.fromOffset() != null && s.toOffset() < s.fromOffset()) {
            errors.add(new ApiException.FieldError("source.toOffset", "Must not be less than fromOffset."));
        }
        if (s.filter() != null && s.filter().length() > MAX_FILTER) {
            errors.add(new ApiException.FieldError("source.filter", "Must be at most " + MAX_FILTER + " characters."));
        }
        if (t.partition() != null && t.partition() < 0) {
            errors.add(new ApiException.FieldError("target.partition", "Must be 0 or greater."));
        }
        var o = body.options();
        boolean keepKeys = o == null || o.keepKeys() == null || o.keepKeys();
        boolean keepHeaders = o == null || o.keepHeaders() == null || o.keepHeaders();
        boolean keepTimestamps = o != null && Boolean.TRUE.equals(o.keepTimestamps());
        int rps = o == null || o.recordsPerSecond() == null ? ReplayDtos.DEFAULT_RECORDS_PER_SECOND : o.recordsPerSecond();
        int max = o == null || o.maxRecords() == null ? ReplayDtos.DEFAULT_MAX_RECORDS : o.maxRecords();
        if (rps < 1 || rps > ReplayDtos.MAX_RECORDS_PER_SECOND) {
            errors.add(new ApiException.FieldError("options.recordsPerSecond",
                    "Must be between 1 and " + ReplayDtos.MAX_RECORDS_PER_SECOND + "."));
        }
        if (max < 1 || max > ReplayDtos.MAX_MAX_RECORDS) {
            errors.add(new ApiException.FieldError("options.maxRecords",
                    "Must be between 1 and " + ReplayDtos.MAX_MAX_RECORDS + "."));
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        String filter = s.filter() == null || s.filter().isEmpty() ? null : s.filter();
        return new Validated(
                new Source(sourceCluster, s.topic(), s.partition(), s.fromOffset(), s.toOffset(), filter),
                new Target(targetCluster, t.topic(), t.partition()),
                new Options(keepKeys, keepHeaders, keepTimestamps, rps, max));
    }

    private static UUID uuid(String text, String field, List<ApiException.FieldError> errors) {
        if (text == null) {
            errors.add(new ApiException.FieldError(field, "Is required."));
            return null;
        }
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            errors.add(new ApiException.FieldError(field, "Must be a UUID."));
            return null;
        }
    }

    private static void topic(String name, String field, List<ApiException.FieldError> errors) {
        if (name == null || !TopicService.TOPIC_NAME.matcher(name).matches()) {
            errors.add(new ApiException.FieldError(field, "Is required and must match [A-Za-z0-9._-]{1,249}."));
        }
    }

    // ---- payload visibility -----------------------------------------------------------------------------------

    /** The job as this caller may see it: below the workspace's payload role, no content (ADR-0026). */
    public Job view(WorkspaceContext ctx, Job job) {
        return settings.payloadsVisible(ctx) ? job : withoutContent(job);
    }

    public Paging.Page<Job> view(WorkspaceContext ctx, Paging.Page<Job> page) {
        return settings.payloadsVisible(ctx)
                ? page : new Paging.Page<>(page.items().stream().map(ReplayService::withoutContent).toList(), page.nextCursor());
    }

    private static Job withoutContent(Job j) {
        Source s = j.source();
        Plan p = j.plan();
        return new Job(j.id(), j.status(),
                new Source(s.clusterId(), s.topic(), s.partition(), s.fromOffset(), s.toOffset(), null,
                        s.clusterName()),
                j.target(),
                j.options(), new Plan(p.records(), p.bytes(), p.firstOffset(), p.lastOffset(), p.production(),
                        p.samples().stream().map(Event::withoutContent).toList()),
                j.recordsDone(), j.lastSourceOffset(), j.requestedBy(), j.approvedBy(), j.createdAt(), j.updatedAt(),
                j.expiresAt(), j.error(), j.proposedByModel(), j.proposalReportId());
    }

    // ---- read -------------------------------------------------------------------------------------------------

    public Job get(UUID ws, String replayId) {
        return load(ws, replayId).job();
    }

    public Paging.Page<Job> list(UUID ws, Integer limitParam, String cursor, String status) {
        int limit = Paging.limit(limitParam);
        if (status != null && !Status.ALL.contains(status)) {
            throw ApiException.validation("status", "Must be one of " + String.join(", ", Status.ALL) + ".");
        }
        Cursors.Keyset after = cursor == null ? null : Cursors.decodeKeyset(cursor);
        List<Stored> rows = tx.inWorkspace(ws, () -> repository.page(
                ws, status, after == null ? null : after.createdAt(), after == null ? null : after.id(), limit + 1));
        List<Job> jobs = rows.stream().map(Stored::job).toList();
        if (jobs.size() <= limit) {
            return new Paging.Page<>(jobs, null);
        }
        List<Job> items = new ArrayList<>(jobs.subList(0, limit));
        Job last = items.get(limit - 1);
        return new Paging.Page<>(items, Cursors.encodeKeyset(last.createdAt(), last.id()));
    }

    private Stored load(UUID ws, String replayId) {
        UUID id;
        try {
            id = UUID.fromString(replayId);
        } catch (IllegalArgumentException e) {
            throw ApiException.notFound("Replay");
        }
        return tx.inWorkspace(ws, () -> repository.find(ws, id)).orElseThrow(() -> ApiException.notFound("Replay"));
    }

    // ---- approve, reject, cancel ------------------------------------------------------------------------------

    public Job approve(WorkspaceContext ctx, String replayId, String confirmTopic) {
        UUID ws = ctx.id();
        Job job = load(ws, replayId).job();
        requirePlanned(ws, job, "approved");

        Cluster target;
        try {
            target = clusters.get(ws, job.target().clusterId().toString());
        } catch (ApiException e) {
            throw ApiException.conflict("The target cluster no longer exists.");
        }
        boolean production = job.plan().production() || !target.isSandbox();
        if (production) {
            if (ctx.caller() instanceof Caller.Token || ctx.caller() instanceof Caller.Key) {
                // The typed confirmation is a human step (ADR-0024): an access token or a workspace API key may plan a
                // production replay but never approve it.
                throw ApiException.forbidden("A production replay cannot be approved with an access token or an API key; "
                        + "an admin approves it in the console.");
            }
            if (!ctx.role().atLeast(Role.ADMIN)) {
                throw ApiException.forbidden("A production replay (the target cluster is not a sandbox) needs an admin.");
            }
            if (confirmTopic == null || !confirmTopic.equals(job.target().topic())) {
                throw ApiException.forbidden("A production replay needs confirmTopic equal to the target topic name.");
            }
        }
        UUID approver = requester(ws, ctx.caller());
        if (production && approver.equals(job.requestedBy().id()) && settings.requiresSecondApprover(ws)) {
            throw ApiException.forbidden("A second admin must approve this replay: you planned it.");
        }
        // A model's proposal is allowed into production only with a second approver (ADR-0028), still at approval.
        if (production && job.proposedByModel() && !settings.requiresSecondApprover(ws)) {
            throw ApiException.conflict("A model proposed this replay, so approving it into a production cluster needs "
                    + "the workspace to require a second approver, which it no longer does. Plan the replay by hand "
                    + "instead.");
        }
        revalidate(ws, job);

        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Job approved = tx.inWorkspace(ws, () -> {
            if (!repository.approve(ws, job.id(), approver, now, target.isSandbox(), target.bootstrapServers())) {
                throw ApiException.conflict("The replay is no longer planned.");
            }
            Job updated = repository.find(ws, job.id()).orElseThrow().job();
            Map<String, Object> d = details(updated);
            d.put("production", production);
            d.put("approver", updated.approvedBy().email());
            audit.append(ws, "replay.approved", job.id().toString(), d);
            return updated;
        });
        log.info("Approved replay {}", approved.id());
        return approved;
    }

    /** The source range must still exist as planned, and the target topic too. */
    private void revalidate(UUID ws, Job job) {
        Source source = job.source();
        try {
            PartitionMetadata bounds = runner.run(ws, source.clusterId().toString(),
                    session -> planner.bounds(session, source));
            if (bounds.startOffset() > source.fromOffset() || bounds.endOffset() <= job.plan().lastOffset()) {
                throw ApiException.conflict("The source range no longer exists as planned (the partition now covers offsets "
                        + bounds.startOffset() + " to " + (bounds.endOffset() - 1) + "). Plan the replay again.");
            }
        } catch (ApiException e) {
            if (e.status().value() == 404 || e.status().value() == 400) {
                throw ApiException.conflict("The source topic or partition no longer exists. Plan the replay again.");
            }
            throw e;
        }
        Target target = job.target();
        runner.run(ws, target.clusterId().toString(), session -> {
            if (session.describeTopics(List.of(target.topic())).isEmpty()) {
                throw ApiException.conflict("The target topic no longer exists; a replay never creates topics.");
            }
            return null;
        });
    }

    public Job reject(WorkspaceContext ctx, String replayId) {
        UUID ws = ctx.id();
        Job job = load(ws, replayId).job();
        requirePlanned(ws, job, "rejected");
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        return tx.inWorkspace(ws, () -> {
            if (!repository.reject(ws, job.id(), now)) {
                throw ApiException.conflict("The replay is no longer planned.");
            }
            Job updated = repository.find(ws, job.id()).orElseThrow().job();
            audit.append(ws, "replay.rejected", job.id().toString(), details(updated));
            return updated;
        });
    }

    public Job cancel(WorkspaceContext ctx, String replayId) {
        UUID ws = ctx.id();
        Stored stored = load(ws, replayId);
        Job job = stored.job();
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        return tx.inWorkspace(ws, () -> {
            Job current = repository.find(ws, job.id()).orElseThrow().job();
            if (Status.APPROVED.equals(current.status())) {
                if (repository.cancelApproved(ws, job.id(), now)) {
                    Job updated = repository.find(ws, job.id()).orElseThrow().job();
                    audit.append(ws, "replay.cancelled", job.id().toString(), details(updated));
                    return updated;
                }
                current = repository.find(ws, job.id()).orElseThrow().job();
            }
            if (Status.RUNNING.equals(current.status())) {
                if (repository.requestCancel(ws, job.id(), now)) {
                    audit.append(ws, "replay.cancel_requested", job.id().toString(), details(current));
                    return repository.find(ws, job.id()).orElseThrow().job();
                }
                current = repository.find(ws, job.id()).orElseThrow().job();
            }
            throw ApiException.conflict("Only an approved or running replay can be cancelled; this one is "
                    + current.status() + ".");
        });
    }

    /** 409 unless the job is planned and not expired; an overdue planned job is marked expired first. */
    private void requirePlanned(UUID ws, Job job, String verb) {
        if (Status.PLANNED.equals(job.status())) {
            Instant now = Instant.now(clock);
            if (job.expiresAt().isAfter(now)) {
                return;
            }
            expire(ws, job.id());
            throw ApiException.conflict("The replay expired (it was not approved within "
                    + properties.replay().approvalWindow().toHours() + " hours). Plan it again.");
        }
        throw ApiException.conflict("Only a planned replay can be " + verb + "; this one is " + job.status() + ".");
    }

    // ---- expiry -----------------------------------------------------------------------------------------------

    /** Marks one overdue planned job expired and audits it. Idempotent. */
    void expire(UUID ws, UUID id) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        tx.inWorkspace(ws, () -> {
            if (repository.expire(ws, id, now)) {
                Job updated = repository.find(ws, id).orElseThrow().job();
                audit.append(ws, AuditActor.system("replay-worker"), "replay.expired", id.toString(), details(updated));
            }
        });
    }

    /** Marks every overdue planned job in every workspace expired (the scheduled sweep). Returns how many were found. */
    public int expireStale() {
        Instant now = Instant.now(clock);
        List<Candidate> overdue = tx.asReplayWorker(() -> repository.expirable(now, 100));
        for (Candidate c : overdue) {
            expire(c.workspaceId(), c.id());
        }
        return overdue.size();
    }

    // ---- audit ------------------------------------------------------------------------------------------------

    /** Source, target, counts and people; never payloads. */
    static Map<String, Object> details(Job job) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("sourceCluster", job.source().clusterId().toString());
        d.put("sourceTopic", job.source().topic());
        d.put("sourcePartition", job.source().partition());
        d.put("fromOffset", job.source().fromOffset());
        d.put("toOffset", job.source().toOffset());
        d.put("filtered", job.source().filter() != null);
        d.put("targetCluster", job.target().clusterId().toString());
        d.put("targetTopic", job.target().topic());
        d.put("plannedRecords", job.plan().records());
        d.put("plannedBytes", job.plan().bytes());
        d.put("production", job.plan().production());
        if (job.proposedByModel()) {
            d.put("proposedByModel", true);
            d.put("reportId", job.proposalReportId().toString());
        }
        d.put("recordsDone", job.recordsDone());
        d.put("requestedBy", job.requestedBy().email());
        if (job.approvedBy() != null) {
            d.put("approvedBy", job.approvedBy().email());
        }
        if (job.error() != null) {
            d.put("error", job.error());
        }
        return d;
    }
}
