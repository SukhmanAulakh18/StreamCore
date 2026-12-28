package io.github.sukhmanaulakh18.streamcore.controlplane.token;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Cursors;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Paging;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Personal access tokens (ADR-0024, threat T-22): hashed at rest, shown once, one workspace, never above the user. */
@Service
public class AccessTokenService {

    static final int MAX_NAME = 64;
    static final int DEFAULT_DAYS = 30;
    static final int MAX_DAYS = 365;

    public record AccessToken(
            UUID id, String name, String prefix, String role, UserView user, Instant createdAt, Instant expiresAt,
            Instant lastUsedAt, Instant revokedAt) {}

    public record AccessTokenCreated(
            UUID id, String name, String prefix, String role, UserView user, Instant createdAt, Instant expiresAt,
            Instant lastUsedAt, Instant revokedAt, String token) {}

    private final AccessTokenRepository repository;
    private final WorkspaceTx tx;
    private final JdbcClient jdbc;
    private final AuditLog audit;
    private final Clock clock;

    AccessTokenService(AccessTokenRepository repository, WorkspaceTx tx, JdbcClient jdbc, AuditLog audit, Clock clock) {
        this.repository = repository;
        this.tx = tx;
        this.jdbc = jdbc;
        this.audit = audit;
        this.clock = clock;
    }

    /**
     * The caller for a presented token; empty for unknown, malformed, expired and revoked tokens and for users who are
     * no longer members, alike. Every case hashes the presented value and looks the hash up. The role is read from the
     * membership on each call, so a demotion applies to the next request.
     */
    public Optional<Caller.Token> authenticate(String presented) {
        byte[] hash = AccessTokens.hash(presented);
        return tx.inTransaction(() -> {
            Optional<AccessTokenRepository.Row> found = repository.findByHash(hash);
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            if (found.isEmpty() || found.get().revokedAt() != null || !found.get().expiresAt().isAfter(now)) {
                return Optional.<Caller.Token>empty();
            }
            AccessTokenRepository.Row row = found.get();
            Optional<Role> current = jdbc.sql("select role from memberships where workspace_id = :ws and user_id = :u")
                    .param("ws", row.workspaceId()).param("u", row.userId())
                    .query(String.class).optional().map(Role::parse);
            if (current.isEmpty()) {
                return Optional.<Caller.Token>empty();
            }
            Role granted = Role.parse(row.role());
            Role effective = current.get().atLeast(granted) ? granted : current.get();
            Caller.Token caller = new Caller.Token(row.id(), AccessTokens.PREFIX + row.prefix(), row.userId(),
                    row.email(), row.workspaceId(), effective);
            WorkspaceTx.setWorkspace(jdbc, row.workspaceId());
            if (row.lastUsedAt() != null) {
                repository.touch(row.id(), now);
            } else if (repository.markFirstUse(row.id(), now)) {
                audit.append(row.workspaceId(), AuditActor.of(caller), "access_token.first_used", caller.prefix(),
                        Map.of("name", row.name()));
            }
            return Optional.of(caller);
        });
    }

    public AccessTokenCreated create(WorkspaceContext ctx, Caller.User user, String name, String roleValue,
            Integer expiresInDays) {
        List<ApiException.FieldError> errors = new ArrayList<>();
        String cleanName = name == null ? "" : name.strip();
        if (cleanName.isEmpty() || cleanName.length() > MAX_NAME
                || cleanName.codePoints().anyMatch(Character::isISOControl)) {
            errors.add(new ApiException.FieldError("name", "Must be 1 to " + MAX_NAME + " characters of plain text."));
        }
        Role role = Role.parse(roleValue);
        if (role == null || role == Role.OWNER) {
            errors.add(new ApiException.FieldError("role", "Must be one of viewer, operator, admin."));
        }
        int days = expiresInDays == null ? DEFAULT_DAYS : expiresInDays;
        if (days < 1 || days > MAX_DAYS) {
            errors.add(new ApiException.FieldError("expiresInDays", "Must be between 1 and " + MAX_DAYS + "."));
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        if (!ctx.role().atLeast(role)) {
            throw ApiException.forbidden("A token cannot have a higher role than you have.");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        String token = AccessTokens.generate();
        return tx.inWorkspace(ctx.id(), () -> {
            AccessTokenRepository.Row row = repository.insert(ctx.id(), user.id(), cleanName,
                    AccessTokens.displayPrefix(token), AccessTokens.hash(token), role.value(), now,
                    now.plus(days, ChronoUnit.DAYS));
            AccessToken v = view(row);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("name", cleanName);
            details.put("role", role.value());
            details.put("expiresAt", v.expiresAt().toString());
            audit.append(ctx.id(), "access_token.created", v.prefix(), details);
            return new AccessTokenCreated(v.id(), v.name(), v.prefix(), v.role(), v.user(), v.createdAt(), v.expiresAt(),
                    v.lastUsedAt(), v.revokedAt(), token);
        });
    }

    /** The caller's tokens, or with {@code all} (admins) everyone's. Newest first; never a secret or a hash. */
    public Paging.Page<AccessToken> list(WorkspaceContext ctx, Caller.User user, boolean all, Integer limitParam,
            String cursor) {
        if (all && !ctx.role().atLeast(Role.ADMIN)) {
            throw ApiException.forbidden("Listing other members' tokens needs the admin role.");
        }
        int limit = Paging.limit(limitParam);
        Cursors.Keyset after = cursor == null ? null : Cursors.decodeKeyset(cursor);
        List<AccessTokenRepository.Row> rows = tx.inWorkspace(ctx.id(), () -> repository.page(ctx.id(),
                all ? null : user.id(), after == null ? null : after.createdAt(), after == null ? null : after.id(),
                limit + 1));
        List<AccessToken> items = rows.stream().limit(limit).map(AccessTokenService::view).toList();
        String next = rows.size() > limit
                ? Cursors.encodeKeyset(items.get(limit - 1).createdAt(), items.get(limit - 1).id()) : null;
        return new Paging.Page<>(items, next);
    }

    /** Own tokens, or any token in the workspace for an admin. Revoking a revoked token does nothing. */
    public void revoke(WorkspaceContext ctx, Caller.User user, UUID tokenId) {
        tx.inWorkspace(ctx.id(), () -> {
            AccessTokenRepository.Row row = repository.find(ctx.id(), tokenId)
                    .filter(r -> r.userId().equals(user.id()) || ctx.role().atLeast(Role.ADMIN))
                    .orElseThrow(() -> ApiException.notFound("Access token"));
            if (repository.revoke(ctx.id(), tokenId, clock.instant().truncatedTo(ChronoUnit.MICROS))) {
                audit.append(ctx.id(), "access_token.revoked", AccessTokens.PREFIX + row.prefix(),
                        Map.of("name", row.name(), "owner", row.email()));
            }
        });
    }

    /** Revokes a removed member's tokens, so they do not come back if the user rejoins. Call inside a transaction. */
    public int revokeForMember(UUID workspaceId, UUID userId, String reason) {
        WorkspaceTx.setWorkspace(jdbc, workspaceId);
        List<String> prefixes = repository.revokeOfUser(workspaceId, userId, clock.instant().truncatedTo(ChronoUnit.MICROS));
        for (String prefix : prefixes) {
            audit.append(workspaceId, "access_token.revoked", AccessTokens.PREFIX + prefix, Map.of("reason", reason));
        }
        return prefixes.size();
    }

    /**
     * Revokes every token of a user whose password changed, so that a stolen token does not outlive the change. One
     * audit event per workspace that had tokens, naming the display prefixes. Call inside a transaction.
     */
    public void revokeForPasswordChange(UUID userId, List<UUID> workspaceIds) {
        revokeForPasswordChange(userId, workspaceIds, AuditActor.current());
    }

    /** As above, for a change made by someone who is not signed in: a password reset link. */
    public void revokeForPasswordChange(UUID userId, List<UUID> workspaceIds, AuditActor actor) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        // Sorted, so that transactions take the audit chain locks in one order.
        for (UUID workspaceId : workspaceIds.stream().sorted().toList()) {
            WorkspaceTx.setWorkspace(jdbc, workspaceId);
            List<String> prefixes = repository.revokeOfUser(workspaceId, userId, now).stream()
                    .map(p -> AccessTokens.PREFIX + p).toList();
            if (!prefixes.isEmpty()) {
                audit.append(workspaceId, actor, "access_token.revoked", userId.toString(),
                        Map.of("reason", "password_changed", "tokens", prefixes));
            }
        }
    }

    private static AccessToken view(AccessTokenRepository.Row r) {
        return new AccessToken(r.id(), r.name(), AccessTokens.PREFIX + r.prefix(), r.role(),
                new UserView(r.userId(), r.email(), r.displayName()), r.createdAt(), r.expiresAt(), r.lastUsedAt(),
                r.revokedAt());
    }
}
