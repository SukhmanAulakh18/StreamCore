package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.Cluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.Proposal;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.OffsetReset;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetService;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayService;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceSettingsService;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * What a person does with a model's proposal (ADR-0028, ADR-0038): plan it as an ordinary replay or offset reset, with
 * that person as the requester, or dismiss it. Planning goes through {@link ReplayService} or {@link OffsetResetService},
 * so every check of one applies.
 */
@Service
public class ProposalService {

    private static final String CLOSED = "The proposal was already planned or dismissed.";

    private final DiagnosticsRepository repository;
    private final ReplayService replays;
    private final OffsetResetService offsetResets;
    private final ClusterService clusters;
    private final WorkspaceSettingsService settings;
    private final WorkspaceTx tx;
    private final AuditLog audit;

    public ProposalService(DiagnosticsRepository repository, ReplayService replays,
            OffsetResetService offsetResets, ClusterService clusters, WorkspaceSettingsService settings, WorkspaceTx tx,
            AuditLog audit) {
        this.offsetResets = offsetResets;
        this.repository = repository;
        this.replays = replays;
        this.clusters = clusters;
        this.settings = settings;
        this.tx = tx;
        this.audit = audit;
    }

    public ReplayDtos.Job plan(WorkspaceContext ctx, String reportId) {
        UUID ws = ctx.id();
        DiagnosticReport report = open(ws, reportId, Proposal.REPLAY);
        Proposal p = report.model().proposal();
        String id = cluster(ws, report).id().toString();
        var request = new ReplayDtos.Create(
                new ReplayDtos.CreateSource(id, p.sourceTopic(), p.sourcePartition(), p.fromOffset(), p.toOffset(), null),
                new ReplayDtos.CreateTarget(id, p.targetTopic(), null), null);
        // A key of its own: the proposal's state, not the key, is what allows only one replay.
        return replays.create(ctx, "proposal-" + UUID.randomUUID(), request,
                origin(ws, report, "replayId")).job();
    }

    public OffsetReset planOffsetReset(WorkspaceContext ctx, String reportId) {
        UUID ws = ctx.id();
        DiagnosticReport report = open(ws, reportId, Proposal.OFFSET_RESET);
        Proposal p = report.model().proposal();
        var request = new OffsetResetDtos.Create(cluster(ws, report).id().toString(), p.group(), p.topic(), null,
                new OffsetResetDtos.Target(p.offsetTarget(), p.timestamp(), null, p.shift()), p.reason());
        return offsetResets.create(ctx, "proposal-" + UUID.randomUUID(), request,
                origin(ws, report, "offsetResetId")).reset();
    }

    /** The report's cluster, if the workspace still allows proposals into it: both may have changed since the report. */
    private Cluster cluster(UUID ws, DiagnosticReport report) {
        if (!settings.modelProposals(ws)) {
            throw ApiException.conflict("Model proposals are turned off in this workspace.");
        }
        Cluster cluster = clusters.get(ws, report.clusterId().toString());
        if (!cluster.isSandbox() && !settings.requiresSecondApprover(ws)) {
            throw ApiException.conflict("A proposal into a production cluster needs the workspace to require a second "
                    + "approver.");
        }
        return cluster;
    }

    private ReplayDtos.ModelOrigin origin(UUID ws, DiagnosticReport report, String field) {
        return new ReplayDtos.ModelOrigin(report.id(), createdId -> {
            if (!repository.closeProposal(ws, report.id(), Proposal.PLANNED, field, createdId)) {
                throw ApiException.conflict(CLOSED);
            }
            Map<String, Object> details = details(report.model().proposal());
            details.put(field, createdId.toString());
            audit.append(ws, "diagnosis.proposal_planned", report.id().toString(), details);
        });
    }

    public void dismiss(WorkspaceContext ctx, String reportId) {
        UUID ws = ctx.id();
        DiagnosticReport report = open(ws, reportId, null);
        tx.inWorkspace(ws, () -> {
            if (!repository.closeProposal(ws, report.id(), Proposal.DISMISSED, null)) {
                throw ApiException.conflict(CLOSED);
            }
            audit.append(ws, "diagnosis.proposal_dismissed", report.id().toString(),
                    details(report.model().proposal()));
        });
    }

    /** 404 for no such report or no proposal of the kind on it, 409 for one already planned or dismissed. */
    private DiagnosticReport open(UUID ws, String reportId, String kind) {
        UUID id;
        try {
            id = UUID.fromString(reportId);
        } catch (IllegalArgumentException e) {
            throw ApiException.notFound("Diagnostic report");
        }
        DiagnosticReport report = tx.inWorkspace(ws, () -> repository.findById(ws, id))
                .orElseThrow(() -> ApiException.notFound("Diagnostic report"));
        if (report.model() == null || report.model().proposal() == null
                || kind != null && !kind.equals(report.model().proposal().kind())) {
            throw ApiException.notFound("Proposal");
        }
        if (!Proposal.OPEN.equals(report.model().proposal().status())) {
            throw ApiException.conflict(CLOSED);
        }
        return report;
    }

    private static Map<String, Object> details(Proposal p) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("kind", p.kind());
        if (Proposal.OFFSET_RESET.equals(p.kind())) {
            d.put("group", p.group());
            d.put("topic", p.topic());
        } else {
            d.put("sourceTopic", p.sourceTopic());
            d.put("targetTopic", p.targetTopic());
        }
        return d;
    }
}
