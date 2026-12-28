package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.CallerAuthentication;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.InviteService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.Member;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.Membership;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.SessionOnly;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.TokenAllowed;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.Workspace;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceDeletionService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceSettings;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceSettingsService;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Workspaces, members and invites. */
@RestController
@RequestMapping("/api/v1")
public class WorkspaceController {

    public record WorkspaceCreate(String slug, String name) {}

    public record NameBody(String name) {}

    public record RoleBody(String role) {}

    public record DeleteBody(String confirmName) {}

    public record InviteBody(String role, String note) {}

    public record SettingsBody(Boolean requireSecondApprover, String payloadMinRole, Boolean requireSso,
            Boolean requireMfa, Boolean modelProposals) {}

    private final WorkspaceService workspaces;
    private final InviteService invites;
    private final WorkspaceSettingsService settings;

    private final WorkspaceDeletionService deletion;

    public WorkspaceController(WorkspaceService workspaces, InviteService invites, WorkspaceSettingsService settings,
            WorkspaceDeletionService deletion) {
        this.deletion = deletion;
        this.workspaces = workspaces;
        this.invites = invites;
        this.settings = settings;
    }

    @GetMapping("/workspaces")
    @TokenAllowed
    public Paging.Page<Membership> list(@RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return workspaces.list(CallerAuthentication.current().orElseThrow(ApiException::unauthorized), limit, cursor);
    }

    @PostMapping("/workspaces")
    @SessionOnly
    public ResponseEntity<Workspace> create(@RequestBody WorkspaceCreate body) {
        Workspace ws = workspaces.create((Caller.User) CallerAuthentication.current().orElseThrow(), body.slug(), body.name());
        return ResponseEntity.created(URI.create("/api/v1/workspaces/" + ws.slug())).body(ws);
    }

    @GetMapping("/workspaces/{ws}")
    @MinRole(Role.VIEWER)
    public Membership get(WorkspaceContext ctx) {
        return workspaces.membership(ctx);
    }

    @SessionOnly
    @PatchMapping("/workspaces/{ws}")
    @MinRole(Role.OWNER)
    public Workspace rename(WorkspaceContext ctx, @RequestBody NameBody body) {
        return workspaces.rename(ctx, body.name());
    }

    @SessionOnly
    @DeleteMapping("/workspaces/{ws}")
    @MinRole(Role.OWNER)
    public ResponseEntity<Void> delete(WorkspaceContext ctx, @RequestBody(required = false) DeleteBody body) {
        deletion.delete(ctx, body == null ? null : body.confirmName());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/workspaces/{ws}/settings")
    @MinRole(Role.VIEWER)
    public WorkspaceSettings settings(WorkspaceContext ctx) {
        return settings.get(ctx.id());
    }

    @SessionOnly
    @PatchMapping("/workspaces/{ws}/settings")
    @MinRole(Role.OWNER)
    public WorkspaceSettings updateSettings(WorkspaceContext ctx, @RequestBody SettingsBody body) {
        return settings.update(ctx, body.requireSecondApprover(), body.payloadMinRole(), body.requireSso(),
                body.requireMfa(), body.modelProposals());
    }

    @GetMapping("/workspaces/{ws}/members")
    @MinRole(Role.VIEWER)
    public Paging.Page<Member> members(WorkspaceContext ctx, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return workspaces.members(ctx, limit, cursor);
    }

    @SessionOnly
    @PatchMapping("/workspaces/{ws}/members/{userId}")
    @MinRole(Role.ADMIN)
    public Member updateMember(WorkspaceContext ctx, @PathVariable String userId, @RequestBody RoleBody body) {
        return workspaces.updateMember(ctx, uuid(userId, "Member"), body.role());
    }

    @SessionOnly
    @DeleteMapping("/workspaces/{ws}/members/{userId}")
    @MinRole(Role.ADMIN)
    public ResponseEntity<Void> removeMember(WorkspaceContext ctx, @PathVariable String userId) {
        workspaces.removeMember(ctx, uuid(userId, "Member"));
        return ResponseEntity.noContent().build();
    }

    @SessionOnly
    @GetMapping("/workspaces/{ws}/invites")
    @MinRole(Role.ADMIN)
    public Map<String, List<InviteService.Invite>> listInvites(WorkspaceContext ctx) {
        return Map.of("items", invites.list(ctx.id()));
    }

    @SessionOnly
    @PostMapping("/workspaces/{ws}/invites")
    @MinRole(Role.ADMIN)
    public ResponseEntity<InviteCreated> createInvite(WorkspaceContext ctx, @RequestBody InviteBody body) {
        InviteService.Created c = invites.create(ctx, body.role(), body.note());
        InviteService.Invite i = c.invite();
        return ResponseEntity.status(201).body(new InviteCreated(
                i.id(), i.role(), i.note(), i.createdBy(), i.createdAt(), i.expiresAt(), c.token(), c.url()));
    }

    public record InviteCreated(
            UUID id, String role, String note, io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView createdBy, java.time.Instant createdAt,
            java.time.Instant expiresAt, String token, String url) {}

    @SessionOnly
    @DeleteMapping("/workspaces/{ws}/invites/{inviteId}")
    @MinRole(Role.ADMIN)
    public ResponseEntity<Void> revokeInvite(WorkspaceContext ctx, @PathVariable String inviteId) {
        invites.revoke(ctx.id(), uuid(inviteId, "Invite"));
        return ResponseEntity.noContent().build();
    }

    /** {@code signedIn} lets the invite page skip asking who the visitor is, which fails when they are signed out. */
    public record InvitePreview(String workspaceName, String role, Instant expiresAt, boolean signedIn) {}

    @GetMapping("/invites/{token}")
    public InvitePreview previewInvite(@PathVariable String token) {
        InviteService.Preview preview = invites.preview(token);
        boolean signedIn = CallerAuthentication.current().filter(Caller.User.class::isInstance).isPresent();
        return new InvitePreview(preview.workspaceName(), preview.role(), preview.expiresAt(), signedIn);
    }

    @PostMapping("/invites/{token}")
    @SessionOnly
    public Membership acceptInvite(@PathVariable String token) {
        return invites.accept((Caller.User) CallerAuthentication.current().orElseThrow(), token);
    }

    static UUID uuid(String value, String what) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw ApiException.notFound(what);
        }
    }
}
