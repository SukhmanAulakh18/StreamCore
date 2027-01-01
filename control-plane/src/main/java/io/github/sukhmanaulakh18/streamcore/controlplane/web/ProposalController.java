package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.ProposalService;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.OffsetReset;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Job;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.SessionOnly;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A person's decision on a model's proposed action (ADR-0028). Session only: neither an access token nor an API key
 * can turn a proposal into a replay.
 */
@RestController
@RequestMapping("/api/v1/workspaces/{ws}/diagnostics/reports/{reportId}/proposal")
public class ProposalController {

    private final ProposalService proposals;
    private final ReplayService replays;

    public ProposalController(ProposalService proposals, ReplayService replays) {
        this.proposals = proposals;
        this.replays = replays;
    }

    @SessionOnly
    @MinRole(Role.OPERATOR)
    @PostMapping("/plan")
    public ResponseEntity<Job> plan(WorkspaceContext ctx, @PathVariable String reportId) {
        Job job = proposals.plan(ctx, reportId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .location(URI.create("/api/v1/workspaces/" + ctx.slug() + "/replays/" + job.id()))
                .body(replays.view(ctx, job));
    }

    @SessionOnly
    @MinRole(Role.OPERATOR)
    @PostMapping("/offset-reset")
    public ResponseEntity<OffsetReset> planOffsetReset(WorkspaceContext ctx, @PathVariable String reportId) {
        OffsetReset reset = proposals.planOffsetReset(ctx, reportId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .location(URI.create("/api/v1/workspaces/" + ctx.slug() + "/offset-resets/" + reset.id()))
                .body(reset);
    }

    @SessionOnly
    @MinRole(Role.OPERATOR)
    @PostMapping("/dismiss")
    public ResponseEntity<Void> dismiss(WorkspaceContext ctx, @PathVariable String reportId) {
        proposals.dismiss(ctx, reportId);
        return ResponseEntity.noContent().build();
    }
}
