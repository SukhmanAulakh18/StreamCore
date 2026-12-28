package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.scim.ScimProvisioning;
import io.github.sukhmanaulakh18.streamcore.controlplane.scim.ScimTokenService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.SessionOnly;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The console's side of SCIM: owners manage the token, admins map groups to roles. Console session only. */
@RestController
@RequestMapping("/api/v1/workspaces/{ws}/scim")
public class ScimAdminController {

    public record GroupRoleBody(String groupId, String role) {}

    private final ScimTokenService tokens;
    private final ScimProvisioning provisioning;

    public ScimAdminController(ScimTokenService tokens, ScimProvisioning provisioning) {
        this.tokens = tokens;
        this.provisioning = provisioning;
    }

    @GetMapping("/tokens")
    @MinRole(Role.ADMIN)
    @SessionOnly
    public Map<String, List<ScimTokenService.ScimToken>> listTokens(WorkspaceContext ctx) {
        return Map.of("items", tokens.list(ctx));
    }

    @PostMapping("/tokens")
    @MinRole(Role.OWNER)
    @SessionOnly
    public ResponseEntity<ScimTokenService.ScimTokenCreated> createToken(WorkspaceContext ctx) {
        return ResponseEntity.status(201).body(tokens.create(ctx, ctx.caller().actorId()));
    }

    @DeleteMapping("/tokens/{tokenId}")
    @MinRole(Role.OWNER)
    @SessionOnly
    public ResponseEntity<Void> revokeToken(WorkspaceContext ctx, @PathVariable String tokenId) {
        tokens.revoke(ctx, WorkspaceController.uuid(tokenId, "SCIM token"));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/group-roles")
    @MinRole(Role.ADMIN)
    @SessionOnly
    public Map<String, List<ScimProvisioning.GroupRole>> groupRoles(WorkspaceContext ctx) {
        return Map.of("items", provisioning.groupRoles(ctx));
    }

    @PutMapping("/group-roles")
    @MinRole(Role.ADMIN)
    @SessionOnly
    public ScimProvisioning.GroupRole setGroupRole(WorkspaceContext ctx, @RequestBody GroupRoleBody body) {
        if (body.groupId() == null) {
            throw ApiException.validation("groupId", "Is required.");
        }
        UUID id = WorkspaceController.uuid(body.groupId(), "SCIM group");
        return provisioning.setGroupRole(ctx, id, body.role());
    }
}
