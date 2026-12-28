package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.Cluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.Proposal;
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
 * What a person does with a model's proposal (ADR-0028): plan it as an ordinary replay, with that person as the
 * requester, or dismiss it. Planning goes through {@link ReplayService}, so every check of a replay applies.
 */
@Service
public class ProposalService {

    private static final String CLOSED = "The proposal was already planned or dismissed.";

    private final DiagnosticsRepository repository;
    private final ReplayService replays;
    private final ClusterService clusters;
    private final WorkspaceSettingsService settings;
    private final WorkspaceTx tx;
    private final AuditLog audit;

    public ProposalService(DiagnosticsRepository repository, ReplayService replays, ClusterService clusters,
            WorkspaceSettingsService settings, WorkspaceTx tx, AuditLog audit) {
        this.repository = repository;
        this.replays = replays;
        this.clusters = clusters;
        this.settings = settings;
        this.tx = tx;
        this.audit = audit;
    }

    public ReplayDtos.Job plan(WorkspaceContext ctx, String reportId) {
        UUID ws = ctx.id();
        DiagnosticReport report = open(ws, reportId);
        Proposal p = report.model().proposal();
        // The settings and the cluster may have changed since the report was made.
        if (!settings.modelProposals(ws)) {
            throw ApiException.conflict("Model proposals are turned off in this workspace.");
        }
        Cluster cluster = clusters.get(ws, report.clusterId().toString());
        if (!cluster.isSandbox() && !settings.requiresSecondApprover(ws)) {
            throw ApiException.conflict("A proposal into a production cluster needs the workspace to require a second "
                    + "approver.");
        }
        String id = cluster.id().toString();
        var request = new ReplayDtos.Create(
                new ReplayDtos.CreateSource(id, p.sourceTopic(), p.sourcePartition(), p.fromOffset(), p.toOffset(), null),
                new ReplayDtos.CreateTarget(id, p.targetTopic(), null), null);
        var origin = new ReplayDtos.ModelOrigin(report.id(), replayId -> {
            if (!repository.closeProposal(ws, report.id(), Proposal.PLANNED, replayId)) {
                throw ApiException.conflict(CLOSED);
            }
            Map<String, Object> details = details(p);
            details.put("replayId", replayId.toString());
            audit.append(ws, "diagnosis.proposal_planned", report.id().toString(), details);
        });
        // A key of its own: the proposal's state, not the key, is what allows only one replay.
        return replays.create(ctx, "proposal-" + UUID.randomUUID(), request, origin).job();
    }

    public void dismiss(WorkspaceContext ctx, String reportId) {
        UUID ws = ctx.id();
        DiagnosticReport report = open(ws, reportId);
        tx.inWorkspace(ws, () -> {
            if (!repository.closeProposal(ws, report.id(), Proposal.DISMISSED, null)) {
                throw ApiException.conflict(CLOSED);
            }
            audit.append(ws, "diagnosis.proposal_dismissed", report.id().toString(),
                    details(report.model().proposal()));
        });
    }

    /** 404 for no such report or no proposal on it, 409 for one already planned or dismissed. */
    private DiagnosticReport open(UUID ws, String reportId) {
        UUID id;
        try {
            id = UUID.fromString(reportId);
        } catch (IllegalArgumentException e) {
            throw ApiException.notFound("Diagnostic report");
        }
        DiagnosticReport report = tx.inWorkspace(ws, () -> repository.findById(ws, id))
                .orElseThrow(() -> ApiException.notFound("Diagnostic report"));
        if (report.model() == null || report.model().proposal() == null) {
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
        d.put("sourceTopic", p.sourceTopic());
        d.put("targetTopic", p.targetTopic());
        return d;
    }
}
