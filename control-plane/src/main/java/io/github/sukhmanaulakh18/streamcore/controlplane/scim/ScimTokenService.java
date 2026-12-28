package io.github.sukhmanaulakh18.streamcore.controlplane.scim;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** SCIM tokens (ADR-0029, threat T-29): {@code scim_} and 256 random bits, hashed at rest, shown once. */
@Service
public class ScimTokenService {

    public static final String PREFIX = "scim_";
    private static final int DISPLAY_CHARS = 8;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record ScimToken(UUID id, String prefix, UserView createdBy, Instant createdAt, Instant lastUsedAt,
            Instant revokedAt) {}

    public record ScimTokenCreated(UUID id, String prefix, UserView createdBy, Instant createdAt, Instant lastUsedAt,
            Instant revokedAt, String token) {}

    private final ScimRepository repository;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final Clock clock;
    private final JdbcClient jdbc;

    ScimTokenService(ScimRepository repository, WorkspaceTx tx, AuditLog audit, Clock clock, JdbcClient jdbc) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.tx = tx;
        this.audit = audit;
        this.clock = clock;
    }

    private static byte[] hash(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }

    Optional<ScimPrincipal> authenticate(String presented) {
        if (!presented.startsWith(PREFIX)) {
            return Optional.empty();
        }
        byte[] hash = hash(presented);
        return tx.inTransaction(() -> {
            Optional<ScimRepository.Token> found = repository.tokenByHash(hash).filter(t -> t.revokedAt() == null);
            found.ifPresent(t -> {
                WorkspaceTx.setWorkspace(jdbc, t.workspaceId());
                repository.touch(t.id(), now());
            });
            return found.map(t -> new ScimPrincipal(t.workspaceId(), t.id(), PREFIX + t.prefix()));
        });
    }

    public List<ScimToken> list(WorkspaceContext ctx) {
        return tx.inWorkspace(ctx.id(), () -> repository.tokens(ctx.id()).stream().map(ScimTokenService::view).toList());
    }

    public ScimTokenCreated create(WorkspaceContext ctx, UUID userId) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String prefix = token.substring(PREFIX.length(), PREFIX.length() + DISPLAY_CHARS);
        return tx.inWorkspace(ctx.id(), () -> {
            UUID id = repository.insertToken(ctx.id(), prefix, hash(token), userId, now())
                    .orElseThrow(() -> ApiException.conflict("There is already an active SCIM token. Revoke it first."));
            ScimToken v = view(repository.token(ctx.id(), id).orElseThrow());
            audit.append(ctx.id(), "scim.token_created", v.prefix(), Map.of());
            return new ScimTokenCreated(v.id(), v.prefix(), v.createdBy(), v.createdAt(), v.lastUsedAt(), v.revokedAt(),
                    token);
        });
    }

    /** Revoking a revoked token does nothing. */
    public void revoke(WorkspaceContext ctx, UUID tokenId) {
        tx.inWorkspace(ctx.id(), () -> {
            ScimRepository.Token token = repository.token(ctx.id(), tokenId)
                    .orElseThrow(() -> ApiException.notFound("SCIM token"));
            if (repository.revokeToken(ctx.id(), tokenId, now())) {
                audit.append(ctx.id(), "scim.token_revoked", PREFIX + token.prefix(), Map.of());
            }
        });
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ScimToken view(ScimRepository.Token t) {
        return new ScimToken(t.id(), PREFIX + t.prefix(),
                new UserView(t.createdBy(), t.createdByEmail(), t.createdByName()), t.createdAt(), t.lastUsedAt(),
                t.revokedAt());
    }
}
