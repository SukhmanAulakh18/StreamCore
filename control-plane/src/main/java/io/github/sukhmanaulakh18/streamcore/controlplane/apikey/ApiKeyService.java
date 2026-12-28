package io.github.sukhmanaulakh18.streamcore.controlplane.apikey;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Cursors;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Paging;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** API keys (ADR-0016, threat T-4): hashed at rest, shown once, scoped to one workspace and a role. */
@Service
public class ApiKeyService {

    public record ApiKey(
            UUID id, String name, String prefix, String role, UserView createdBy, Instant createdAt, Instant expiresAt,
            Instant lastUsedAt, Instant revokedAt) {}

    public record ApiKeyCreated(
            UUID id, String name, String prefix, String role, UserView createdBy, Instant createdAt, Instant expiresAt,
            Instant lastUsedAt, Instant revokedAt, String key) {}

    private static final byte[] DUMMY_HASH = ApiKeys.hash("dummy");

    private final ApiKeyRepository repository;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final Clock clock;

    public ApiKeyService(ApiKeyRepository repository, WorkspaceTx tx, AuditLog audit, Clock clock) {
        this.repository = repository;
        this.tx = tx;
        this.audit = audit;
        this.clock = clock;
    }

    /** The caller for a presented key, or empty for unknown, malformed, expired and revoked keys alike. */
    public Optional<Caller.Key> authenticate(String token) {
        ApiKeys.Parsed parsed = ApiKeys.parse(token);
        if (parsed == null) {
            return Optional.empty();
        }
        Optional<ApiKeyRepository.Row> found = repository.findByKeyId(parsed.keyId());
        byte[] stored = found.map(ApiKeyRepository.Row::secretHash).orElse(DUMMY_HASH);
        boolean match = MessageDigest.isEqual(ApiKeys.hash(parsed.secret()), stored);
        Instant now = clock.instant();
        if (found.isEmpty() || !match) {
            return Optional.empty();
        }
        ApiKeyRepository.Row row = found.get();
        if (row.revokedAt() != null || (row.expiresAt() != null && !row.expiresAt().isAfter(now))) {
            return Optional.empty();
        }
        repository.touch(row.id(), now);
        return Optional.of(new Caller.Key(row.id(), "sc_" + row.keyId(), row.workspaceId(), Role.parse(row.role())));
    }

    public ApiKeyCreated create(UUID workspaceId, Caller.User creator, Role creatorRole, String name, String roleValue,
            Integer expiresInDays) {
        List<ApiException.FieldError> errors = new ArrayList<>();
        String cleanName = name == null ? "" : name.strip();
        if (cleanName.isEmpty() || cleanName.length() > 100) {
            errors.add(new ApiException.FieldError("name", "Must be 1 to 100 characters."));
        }
        Role role = Role.parse(roleValue);
        if (role == null || role == Role.OWNER) {
            errors.add(new ApiException.FieldError("role", "Must be one of viewer, operator, admin."));
        }
        if (expiresInDays != null && (expiresInDays < 1 || expiresInDays > 365)) {
            errors.add(new ApiException.FieldError("expiresInDays", "Must be between 1 and 365, or null."));
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        if (!creatorRole.atLeast(role)) {
            throw ApiException.forbidden("A key cannot have a higher role than its creator.");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant expires = expiresInDays == null ? null : now.plus(expiresInDays, ChronoUnit.DAYS);
        ApiKeys.Generated key = ApiKeys.generate();
        return tx.inTransaction(() -> {
            ApiKeyRepository.Row row = repository.insert(
                    workspaceId, key.keyId(), ApiKeys.hash(key.secret()), cleanName, role.value(), creator.id(), now, expires);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("name", cleanName);
            details.put("role", role.value());
            details.put("expiresAt", expires == null ? null : expires.toString());
            audit.append(workspaceId, "api_key.created", key.prefix(), details);
            ApiKey v = view(row);
            return new ApiKeyCreated(v.id(), v.name(), v.prefix(), v.role(), v.createdBy(), v.createdAt(), v.expiresAt(),
                    v.lastUsedAt(), v.revokedAt(), key.full());
        });
    }

    public Paging.Page<ApiKey> list(UUID workspaceId, Integer limitParam, String cursor) {
        int limit = Paging.limit(limitParam);
        Cursors.Keyset after = cursor == null ? null : Cursors.decodeKeyset(cursor);
        List<ApiKeyRepository.Row> rows = repository.page(
                workspaceId, after == null ? null : after.createdAt(), after == null ? null : after.id(), limit + 1);
        List<ApiKey> items = rows.stream().limit(limit).map(ApiKeyService::view).toList();
        String next = rows.size() > limit
                ? Cursors.encodeKeyset(items.get(limit - 1).createdAt(), items.get(limit - 1).id()) : null;
        return new Paging.Page<>(items, next);
    }

    public void revoke(UUID workspaceId, UUID keyId) {
        tx.inTransaction(() -> {
            ApiKeyRepository.Row row = repository.find(workspaceId, keyId).orElseThrow(() -> ApiException.notFound("API key"));
            if (repository.revoke(workspaceId, keyId, clock.instant().truncatedTo(ChronoUnit.MICROS))) {
                audit.append(workspaceId, "api_key.revoked", "sc_" + row.keyId(), Map.of("name", row.name()));
            }
            return null;
        });
    }

    /** Revokes the keys a removed member created; one audit event per key. Call inside the caller's transaction. */
    public int revokeCreatedBy(UUID workspaceId, UUID userId, String reason) {
        List<String> keyIds = repository.revokeCreatedBy(workspaceId, userId, clock.instant().truncatedTo(ChronoUnit.MICROS));
        for (String keyId : keyIds) {
            audit.append(workspaceId, "api_key.revoked", "sc_" + keyId, Map.of("reason", reason));
        }
        return keyIds.size();
    }

    private static ApiKey view(ApiKeyRepository.Row r) {
        return new ApiKey(r.id(), r.name(), "sc_" + r.keyId(), r.role(),
                new UserView(r.createdBy(), r.createdByEmail(), r.createdByName()), r.createdAt(), r.expiresAt(),
                r.lastUsedAt(), r.revokedAt());
    }
}
