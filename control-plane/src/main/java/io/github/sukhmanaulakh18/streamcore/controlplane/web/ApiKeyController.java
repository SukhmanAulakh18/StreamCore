package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeyService;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.SessionOnly;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/workspaces/{ws}/api-keys")
public class ApiKeyController {

    public record CreateBody(String name, String role, Integer expiresInDays) {}

    private final ApiKeyService keys;

    public ApiKeyController(ApiKeyService keys) {
        this.keys = keys;
    }

    @GetMapping
    @MinRole(Role.ADMIN)
    @SessionOnly
    public Paging.Page<ApiKeyService.ApiKey> list(WorkspaceContext ctx, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return keys.list(ctx.id(), limit, cursor);
    }

    @PostMapping
    @MinRole(Role.ADMIN)
    @SessionOnly
    public ResponseEntity<ApiKeyService.ApiKeyCreated> create(WorkspaceContext ctx, @RequestBody CreateBody body) {
        return ResponseEntity.status(201).body(keys.create(
                ctx.id(), (Caller.User) ctx.caller(), ctx.role(), body.name(), body.role(), body.expiresInDays()));
    }

    @DeleteMapping("/{keyId}")
    @MinRole(Role.ADMIN)
    @SessionOnly
    public ResponseEntity<Void> revoke(WorkspaceContext ctx, @PathVariable String keyId) {
        keys.revoke(ctx.id(), WorkspaceController.uuid(keyId, "API key"));
        return ResponseEntity.noContent().build();
    }
}
