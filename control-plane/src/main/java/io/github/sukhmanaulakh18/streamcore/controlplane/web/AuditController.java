package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditEvent;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditTargets;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/workspaces/{ws}/audit-events")
public class AuditController {

    public record Verification(boolean ok, long checked, Long firstBrokenId) {}

    private final AuditLog audit;
    private final AuditTargets targets;
    private final WorkspaceTx tx;

    public AuditController(AuditLog audit, AuditTargets targets, WorkspaceTx tx) {
        this.audit = audit;
        this.targets = targets;
        this.tx = tx;
    }

    @GetMapping
    @MinRole(Role.ADMIN)
    public Paging.Page<AuditEvent> list(WorkspaceContext ctx, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor, @RequestParam(required = false) String action) {
        int size = Paging.limit(limit);
        if (action != null && action.length() > 64) {
            throw ApiException.validation("action", "Must be at most 64 characters.");
        }
        Long before = null;
        if (cursor != null) {
            try {
                before = Long.parseLong(Cursors.decodeText(cursor));
            } catch (NumberFormatException e) {
                throw ApiException.validation("cursor", "Cursor is not valid.");
            }
        }
        Long beforeId = before;
        // "replay.*" and "replay." mean the same as "replay".
        String prefix = action == null ? null : action.replaceFirst("\\.\\*?$", "");
        List<AuditEvent> rows = tx.inWorkspace(ctx.id(),
                () -> targets.label(ctx.id(), audit.page(ctx.id(), beforeId, prefix, size + 1)));
        List<AuditEvent> items = rows.stream().limit(size).toList();
        return new Paging.Page<>(items,
                rows.size() > size ? Cursors.encodeText(String.valueOf(items.get(size - 1).id())) : null);
    }

    @PostMapping("/verification")
    @MinRole(Role.ADMIN)
    public Verification verify(WorkspaceContext ctx) {
        AuditLog.Verification v = tx.inWorkspace(ctx.id(), () -> audit.verify(ctx.id()));
        return new Verification(v.ok(), v.checked(), v.firstBrokenId());
    }
}
