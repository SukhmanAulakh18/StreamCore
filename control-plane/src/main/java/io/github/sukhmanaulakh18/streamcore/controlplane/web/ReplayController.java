package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Approve;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Create;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Created;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Job;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Planned, approved and audited replays (ADR-0019). */
@RestController
@RequestMapping("/api/v1/workspaces/{ws}/replays")
public class ReplayController {

    private final ReplayService replays;

    public ReplayController(ReplayService replays) {
        this.replays = replays;
    }

    @MinRole(Role.VIEWER)
    @GetMapping
    public Paging.Page<Job> list(
            WorkspaceContext ctx, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor, @RequestParam(required = false) String status) {
        return replays.view(ctx, replays.list(ctx.id(), limit, cursor, status));
    }

    @MinRole(Role.OPERATOR)
    @PostMapping
    public ResponseEntity<Job> create(
            WorkspaceContext ctx, @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody Create body) {
        Created result = replays.create(ctx, idempotencyKey, body);
        if (result.existing()) {
            return ResponseEntity.ok(replays.view(ctx, result.job()));
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .location(URI.create("/api/v1/workspaces/" + ctx.slug() + "/replays/" + result.job().id()))
                .body(replays.view(ctx, result.job()));
    }

    @MinRole(Role.VIEWER)
    @GetMapping("/{replayId}")
    public Job get(WorkspaceContext ctx, @PathVariable String replayId) {
        return replays.view(ctx, replays.get(ctx.id(), replayId));
    }

    @MinRole(Role.OPERATOR)
    @PostMapping("/{replayId}/approve")
    public Job approve(WorkspaceContext ctx, @PathVariable String replayId, @RequestBody(required = false) Approve body) {
        return replays.view(ctx, replays.approve(ctx, replayId, body == null ? null : body.confirmTopic()));
    }

    @MinRole(Role.OPERATOR)
    @PostMapping("/{replayId}/reject")
    public Job reject(WorkspaceContext ctx, @PathVariable String replayId) {
        return replays.view(ctx, replays.reject(ctx, replayId));
    }

    @MinRole(Role.OPERATOR)
    @PostMapping("/{replayId}/cancel")
    public Job cancel(WorkspaceContext ctx, @PathVariable String replayId) {
        return replays.view(ctx, replays.cancel(ctx, replayId));
    }
}
