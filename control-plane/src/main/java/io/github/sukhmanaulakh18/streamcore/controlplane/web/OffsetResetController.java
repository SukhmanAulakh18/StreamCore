package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.Approve;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.Create;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.Created;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.OffsetReset;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetService;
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

/** Requested, approved and audited consumer group offset resets (ADR-0038). */
@RestController
@RequestMapping("/api/v1/workspaces/{ws}/offset-resets")
public class OffsetResetController {

    private final OffsetResetService resets;

    public OffsetResetController(OffsetResetService resets) {
        this.resets = resets;
    }

    @MinRole(Role.VIEWER)
    @GetMapping
    public Paging.Page<OffsetReset> list(
            WorkspaceContext ctx, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor, @RequestParam(required = false) String status) {
        return resets.list(ctx.id(), limit, cursor, status);
    }

    @MinRole(Role.OPERATOR)
    @PostMapping
    public ResponseEntity<OffsetReset> create(
            WorkspaceContext ctx, @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody Create body) {
        Created result = resets.create(ctx, idempotencyKey, body, null);
        if (result.existing()) {
            return ResponseEntity.ok(result.reset());
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .location(URI.create("/api/v1/workspaces/" + ctx.slug() + "/offset-resets/" + result.reset().id()))
                .body(result.reset());
    }

    @MinRole(Role.VIEWER)
    @GetMapping("/{offsetResetId}")
    public OffsetReset get(WorkspaceContext ctx, @PathVariable String offsetResetId) {
        return resets.get(ctx.id(), offsetResetId);
    }

    @MinRole(Role.OPERATOR)
    @PostMapping("/{offsetResetId}/approve")
    public OffsetReset approve(WorkspaceContext ctx, @PathVariable String offsetResetId,
            @RequestBody(required = false) Approve body) {
        return resets.approve(ctx, offsetResetId, body == null ? null : body.confirmGroup());
    }

    @MinRole(Role.OPERATOR)
    @PostMapping("/{offsetResetId}/reject")
    public OffsetReset reject(WorkspaceContext ctx, @PathVariable String offsetResetId) {
        return resets.reject(ctx, offsetResetId);
    }

    @MinRole(Role.OPERATOR)
    @PostMapping("/{offsetResetId}/cancel")
    public OffsetReset cancel(WorkspaceContext ctx, @PathVariable String offsetResetId) {
        return resets.cancel(ctx, offsetResetId);
    }
}
