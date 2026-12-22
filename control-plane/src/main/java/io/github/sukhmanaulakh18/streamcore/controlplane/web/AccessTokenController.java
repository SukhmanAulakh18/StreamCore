package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.token.AccessTokenService;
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

/** Personal access tokens. Console session only: no token or API key can create, list or revoke a token. */
@RestController
@RequestMapping("/api/v1/workspaces/{ws}/tokens")
public class AccessTokenController {

    public record CreateBody(String name, String role, Integer expiresInDays) {}

    private final AccessTokenService tokens;

    public AccessTokenController(AccessTokenService tokens) {
        this.tokens = tokens;
    }

    @GetMapping
    @MinRole(Role.VIEWER)
    @SessionOnly
    public Paging.Page<AccessTokenService.AccessToken> list(WorkspaceContext ctx,
            @RequestParam(required = false) String scope, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        if (scope != null && !scope.equals("own") && !scope.equals("all")) {
            throw ApiException.validation("scope", "Must be own or all.");
        }
        return tokens.list(ctx, (Caller.User) ctx.caller(), "all".equals(scope), limit, cursor);
    }

    @PostMapping
    @MinRole(Role.VIEWER)
    @SessionOnly
    public ResponseEntity<AccessTokenService.AccessTokenCreated> create(WorkspaceContext ctx,
            @RequestBody CreateBody body) {
        return ResponseEntity.status(201).body(tokens.create(
                ctx, (Caller.User) ctx.caller(), body.name(), body.role(), body.expiresInDays()));
    }

    @DeleteMapping("/{tokenId}")
    @MinRole(Role.VIEWER)
    @SessionOnly
    public ResponseEntity<Void> revoke(WorkspaceContext ctx, @PathVariable String tokenId) {
        tokens.revoke(ctx, (Caller.User) ctx.caller(), WorkspaceController.uuid(tokenId, "Access token"));
        return ResponseEntity.noContent().build();
    }
}
