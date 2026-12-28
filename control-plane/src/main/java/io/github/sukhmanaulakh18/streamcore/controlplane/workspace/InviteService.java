package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeyRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeys;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Single-use invite links: 32 random bytes, valid 7 days, stored as SHA-256 only. */
@Service
public class InviteService {

    public static final Duration VALIDITY = Duration.ofDays(7);
    public static final int MAX_OPEN = 50;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Created(Invite invite, String token, String url) {}

    public record Invite(UUID id, String role, String note, io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView createdBy, Instant createdAt, Instant expiresAt) {}

    public record Preview(String workspaceName, String role, Instant expiresAt) {}

    private final InviteRepository invites;
    private final WorkspaceRepository workspaces;
    private final ApiKeyRepository keys;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final Clock clock;

    public InviteService(InviteRepository invites, WorkspaceRepository workspaces, ApiKeyRepository keys, WorkspaceTx tx,
            AuditLog audit, Clock clock) {
        this.invites = invites;
        this.workspaces = workspaces;
        this.keys = keys;
        this.tx = tx;
        this.audit = audit;
        this.clock = clock;
    }

    public static byte[] hashToken(String token) {
        return ApiKeys.sha256(token.getBytes(StandardCharsets.UTF_8));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    public Preview preview(String token) {
        return invites.findOpenByHash(hashToken(token), now())
                .map(i -> new Preview(i.workspaceName(), i.role(), i.expiresAt()))
                .orElseThrow(() -> ApiException.notFound("Invite"));
    }

    public Created create(WorkspaceContext ctx, String roleValue, String note) {
        Role role = Role.parse(roleValue);
        if (role == null) {
            throw ApiException.validation("role", "Must be one of viewer, operator, admin, owner.");
        }
        if (note != null && note.length() > 200) {
            throw ApiException.validation("note", "Must be at most 200 characters.");
        }
        if (role == Role.OWNER && ctx.role() != Role.OWNER) {
            throw ApiException.forbidden("Only an owner may invite an owner.");
        }
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        Instant now = now();
        return tx.inTransaction(() -> {
            workspaces.lockMembers(ctx.id());
            if (invites.openCount(ctx.id(), now) >= MAX_OPEN) {
                throw ApiException.conflict("This workspace already has " + MAX_OPEN + " open invites.");
            }
            UUID creator = switch (ctx.caller()) {
                case Caller.User u -> u.id();
                case Caller.Token t -> t.userId();
                case Caller.Key k -> keys.find(ctx.id(), k.id()).orElseThrow(() -> ApiException.notFound("API key")).createdBy();
            };
            UUID id = invites.insert(ctx.id(), hashToken(token), role.value(), note, creator, now, now.plus(VALIDITY));
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("role", role.value());
            audit.append(ctx.id(), "invite.created", id.toString(), details);
            Invite v = view(invites.find(ctx.id(), id).orElseThrow());
            return new Created(v, token, "/invite/" + token);
        });
    }

    public List<Invite> list(UUID workspaceId) {
        return invites.open(workspaceId, now()).stream().map(InviteService::view).toList();
    }

    public void revoke(UUID workspaceId, UUID id) {
        tx.inTransaction(() -> {
            if (!invites.revoke(workspaceId, id, now())) {
                throw ApiException.notFound("Invite");
            }
            audit.append(workspaceId, "invite.revoked", id.toString(), Map.of());
            return null;
        });
    }

    /** A signed-in user joins the invite's workspace. */
    public Membership accept(Caller.User user, String token) {
        return tx.inTransaction(() -> {
            InviteRepository.Open open = invites.findOpenByHash(hashToken(token), now())
                    .orElseThrow(() -> ApiException.notFound("Invite"));
            if (workspaces.roleOf(open.workspaceId(), user.id()).isPresent()) {
                throw ApiException.conflict("You are already a member of this workspace.");
            }
            join(open, user.id(), user.email());
            Workspace ws = workspaces.findById(open.workspaceId()).orElseThrow();
            return new Membership(ws, open.role());
        });
    }

    /** Consumes {@code open} for {@code userId} and records it; call inside the caller's transaction. */
    public void join(InviteRepository.Open open, UUID userId, String email) {
        workspaces.lockMembers(open.workspaceId());
        if (!invites.markUsed(open.id(), userId, now())) {
            throw ApiException.notFound("Invite");
        }
        workspaces.addMember(open.workspaceId(), userId, open.role());
        // The joining user is the actor: during registration there is no signed-in caller to take it from.
        AuditActor joiner = new AuditActor("user", userId, email);
        audit.append(open.workspaceId(), joiner, "invite.accepted", open.id().toString(), Map.of("email", email));
        audit.append(open.workspaceId(), joiner, "member.joined", userId.toString(),
                Map.of("email", email, "role", open.role()));
    }

    private static Invite view(InviteRepository.Listed i) {
        return new Invite(i.id(), i.role(), i.note(), i.createdBy(), i.createdAt(), i.expiresAt());
    }
}
