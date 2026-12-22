package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeyService;
import io.github.sukhmanaulakh18.streamcore.controlplane.token.AccessTokenService;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Cursors;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Paging;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/** Workspaces, members and roles (ADR-0016). Owner-only rules and the last-owner rule live here. */
@Service
public class WorkspaceService {

    private static final Pattern SLUG = Pattern.compile("^[a-z0-9][a-z0-9-]{2,39}$");

    private final WorkspaceRepository repository;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final ApiKeyService apiKeys;
    private final AccessTokenService accessTokens;

    public WorkspaceService(WorkspaceRepository repository, WorkspaceTx tx, AuditLog audit, ApiKeyService apiKeys,
            AccessTokenService accessTokens) {
        this.repository = repository;
        this.tx = tx;
        this.audit = audit;
        this.apiKeys = apiKeys;
        this.accessTokens = accessTokens;
    }

    public Workspace create(Caller.User user, String slug, String name) {
        List<ApiException.FieldError> errors = new java.util.ArrayList<>();
        if (slug == null || !SLUG.matcher(slug).matches()) {
            errors.add(new ApiException.FieldError("slug", "Must be 3 to 40 characters: a-z, 0-9 and '-', starting with a letter or digit."));
        }
        String cleanName = name == null ? "" : name.strip();
        if (cleanName.isEmpty() || cleanName.length() > 100) {
            errors.add(new ApiException.FieldError("name", "Must be 1 to 100 characters."));
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        return tx.inTransaction(() -> {
            Workspace ws = repository.insert(slug, cleanName)
                    .orElseThrow(() -> ApiException.conflict("A workspace with this slug already exists."));
            repository.addMember(ws.id(), user.id(), Role.OWNER.value());
            audit.append(ws.id(), "workspace.created", ws.slug(), Map.of("name", ws.name()));
            return ws;
        });
    }

    public Workspace rename(WorkspaceContext ctx, String name) {
        String cleanName = name == null ? "" : name.strip();
        if (cleanName.isEmpty() || cleanName.length() > 100) {
            throw ApiException.validation("name", "Must be 1 to 100 characters.");
        }
        return tx.inTransaction(() -> {
            Workspace ws = repository.rename(ctx.id(), cleanName).orElseThrow(() -> ApiException.notFound("Workspace"));
            audit.append(ws.id(), "workspace.renamed", ws.slug(), Map.of("name", ws.name()));
            return ws;
        });
    }

    public Membership membership(WorkspaceContext ctx) {
        Workspace ws = repository.findById(ctx.id()).orElseThrow(() -> ApiException.notFound("Workspace"));
        return new Membership(ws, ctx.role().value());
    }

    /** A user's workspaces; an API key sees only its own. */
    public Paging.Page<Membership> list(Caller caller, Integer limitParam, String cursor) {
        int limit = Paging.limit(limitParam);
        String after = cursor == null ? null : Cursors.decodeText(cursor);
        if (caller instanceof Caller.Key key) {
            return only(key.workspaceId(), key.role(), after);
        }
        if (caller instanceof Caller.Token token) {
            return only(token.workspaceId(), token.role(), after);
        }
        List<WorkspaceRepository.Resolved> rows = repository.membershipsOf(((Caller.User) caller).id(), after, limit + 1);
        List<Membership> items = rows.stream().limit(limit).map(r -> new Membership(r.workspace(), r.role())).toList();
        return new Paging.Page<>(items, rows.size() > limit ? Cursors.encodeText(items.get(limit - 1).workspace().slug()) : null);
    }

    /** The one workspace a key or token is bound to. */
    private Paging.Page<Membership> only(UUID workspaceId, Role role, String after) {
        if (after != null) {
            return new Paging.Page<>(List.of(), null);
        }
        List<Membership> one = repository.findById(workspaceId).stream()
                .map(w -> new Membership(w, role.value())).toList();
        return new Paging.Page<>(one, null);
    }

    public List<Membership> allOf(UUID userId) {
        return repository.membershipsOf(userId, null, 10_000).stream()
                .map(r -> new Membership(r.workspace(), r.role())).toList();
    }

    public Paging.Page<Member> members(WorkspaceContext ctx, Integer limitParam, String cursor) {
        int limit = Paging.limit(limitParam);
        String after = cursor == null ? null : Cursors.decodeText(cursor);
        List<WorkspaceRepository.MemberRow> rows = repository.members(ctx.id(), after, limit + 1);
        List<Member> items = rows.stream().limit(limit).map(r -> new Member(r.user(), r.role(), r.joinedAt())).toList();
        return new Paging.Page<>(items, rows.size() > limit ? Cursors.encodeText(items.get(limit - 1).user().email()) : null);
    }

    public Member updateMember(WorkspaceContext ctx, UUID userId, String roleValue) {
        Role role = Role.parse(roleValue);
        if (role == null) {
            throw ApiException.validation("role", "Must be one of viewer, operator, admin, owner.");
        }
        return tx.inTransaction(() -> {
            repository.lockMembers(ctx.id());
            WorkspaceRepository.MemberRow target = repository.member(ctx.id(), userId)
                    .orElseThrow(() -> ApiException.notFound("Member"));
            Role current = Role.parse(target.role());
            if ((role == Role.OWNER || current == Role.OWNER) && ctx.role() != Role.OWNER) {
                throw ApiException.forbidden("Only an owner may grant or change the owner role.");
            }
            if (current == Role.OWNER && role != Role.OWNER && repository.ownerCount(ctx.id()) <= 1) {
                throw ApiException.conflict("The workspace must keep at least one owner.");
            }
            repository.setRole(ctx.id(), userId, role.value());
            if (role.compareTo(current) < 0) {
                apiKeys.revokeCreatedBy(ctx.id(), userId, "creator role lowered");
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("email", target.user().email());
            details.put("from", current.value());
            details.put("to", role.value());
            audit.append(ctx.id(), "member.role_changed", userId.toString(), details);
            return new Member(target.user(), role.value(), target.joinedAt());
        });
    }

    public void removeMember(WorkspaceContext ctx, UUID userId) {
        tx.inTransaction(() -> {
            repository.lockMembers(ctx.id());
            WorkspaceRepository.MemberRow target = repository.member(ctx.id(), userId)
                    .orElseThrow(() -> ApiException.notFound("Member"));
            Role current = Role.parse(target.role());
            if (current == Role.OWNER && ctx.role() != Role.OWNER) {
                throw ApiException.forbidden("Only an owner may remove an owner.");
            }
            if (current == Role.OWNER && repository.ownerCount(ctx.id()) <= 1) {
                throw ApiException.conflict("The workspace must keep at least one owner.");
            }
            repository.removeMember(ctx.id(), userId);
            apiKeys.revokeCreatedBy(ctx.id(), userId, "creator removed from workspace");
            accessTokens.revokeForMember(ctx.id(), userId, "owner removed from workspace");
            audit.append(ctx.id(), "member.removed", userId.toString(),
                    Map.of("email", target.user().email(), "role", current.value()));
            return null;
        });
    }
}
