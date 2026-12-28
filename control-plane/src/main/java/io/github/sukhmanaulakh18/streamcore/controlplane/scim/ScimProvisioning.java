package io.github.sukhmanaulakh18.streamcore.controlplane.scim;

import io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeyService;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties.Auth.Registration;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.token.AccessTokenService;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceRepository;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

/**
 * What a SCIM client may do (ADR-0029, M12.3): manage the memberships of its own workspace, nothing else. It never
 * changes an account (email, password, identity), never grants owner and never touches an owner's membership. Every
 * write is one transaction under the workspace's membership lock, and is audited.
 */
@Service
public class ScimProvisioning {

    public record GroupRole(UUID groupId, String displayName, String role, int members) {}

    /** A user as the identity provider describes it. {@code active} null means the request does not say. */
    static final class UserDraft {
        String userName;
        String externalId;
        String email;
        String givenName;
        String familyName;
        String formattedName;
        String displayName;
        Boolean active;
    }

    static final class GroupDraft {
        String displayName;
        String externalId;
        Set<UUID> members = new LinkedHashSet<>();
    }

    record GroupWithMembers(ScimRepository.Group group, List<ScimRepository.Member> members) {}

    record Listed<T>(List<T> items, long total) {}

    private final ScimRepository repository;
    private final WorkspaceRepository workspaces;
    private final UserRepository users;
    private final ApiKeyService apiKeys;
    private final AccessTokenService accessTokens;
    private final AuditLog audit;
    private final WorkspaceTx tx;
    private final Registration registration;

    ScimProvisioning(ScimRepository repository, WorkspaceRepository workspaces, UserRepository users,
            ApiKeyService apiKeys, AccessTokenService accessTokens, AuditLog audit, WorkspaceTx tx,
            StreamcoreProperties properties) {
        this.registration = properties.auth().registration();
        this.repository = repository;
        this.workspaces = workspaces;
        this.users = users;
        this.apiKeys = apiKeys;
        this.accessTokens = accessTokens;
        this.audit = audit;
        this.tx = tx;
    }

    // ---- users ------------------------------------------------------------------------------------------------

    ScimRepository.User user(ScimPrincipal p, UUID userId) {
        return read(p, () -> requireUser(p, userId));
    }

    Listed<ScimRepository.User> users(ScimPrincipal p, String userName, String externalId, int offset, int limit) {
        return read(p, () -> new Listed<>(repository.users(p.workspaceId(), userName, externalId, offset, limit),
                repository.userCount(p.workspaceId(), userName, externalId)));
    }

    List<ScimRepository.Group> groupsOf(ScimPrincipal p, UUID userId) {
        return read(p, () -> repository.groupsOf(p.workspaceId(), userId));
    }

    ScimRepository.User createUser(ScimPrincipal p, UserDraft draft) {
        if (draft.userName == null) {
            throw ScimException.invalidValue("userName is required.");
        }
        if (draft.email == null) {
            throw ScimException.invalidValue("An email is required: send emails, or a userName that is an email address.");
        }
        Supplier<ScimRepository.User> create = () -> {
            UUID ws = p.workspaceId();
            requireUnused(ws, draft, null);
            UserRepository.Account account = users.insert(draft.email, accountName(draft), null)
                    .map(created -> {
                        audit.append(null, actor(p), "auth.registered", created.id().toString(),
                                Map.of("via", "scim", "workspace", ws.toString()));
                        return created;
                    })
                    .orElseGet(() -> existingAccount(ws, draft.email));
            if (repository.user(ws, account.id()).isPresent()) {
                throw ScimException.uniqueness("This user is already provisioned.");
            }
            boolean active = draft.active == null || draft.active;
            ScimRepository.User record = record(account.id(), draft, active);
            repository.insertUser(ws, record);
            audit.append(ws, actor(p), "scim.user_created", account.id().toString(), Map.of("email", draft.email));
            if (active) {
                join(p, account.id());
            } else {
                deprovision(p, record);
            }
            return requireUser(p, account.id());
        };
        try {
            return write(p, create);
        } catch (UnprovenEmail e) {
            // The refused transaction rolled back, so the refusal is recorded in its own.
            tx.inWorkspace(p.workspaceId(), () -> audit.append(p.workspaceId(), actor(p), "scim.user_refused", null,
                    Map.of("email", draft.email, "reason", "account_email_not_proven")));
            throw ScimException.uniqueness("An account with this email exists, and with open registration nothing proves"
                    + " whose it is. Ask the user to link single sign-on on their Account page, sign in with it once,"
                    + " then provision them again.");
        }
    }

    /**
     * The existing account SCIM may add to this workspace. With open registration anyone can register any address, and
     * anyone may change their address later, so such an account needs a single sign-on identity with this address,
     * verified. A member is already added.
     */
    private UserRepository.Account existingAccount(UUID ws, String email) {
        UserRepository.Account account = users.findByEmail(email).orElseThrow();
        if ((registration == Registration.OPEN || users.emailChanged(account.id()))
                && workspaces.roleOf(ws, account.id()).isEmpty()
                && !repository.hasVerifiedIdentity(account.id(), email)) {
            throw new UnprovenEmail();
        }
        return account;
    }

    private static final class UnprovenEmail extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    ScimRepository.User updateUser(ScimPrincipal p, UUID userId, Consumer<UserDraft> change) {
        return write(p, () -> {
            UUID ws = p.workspaceId();
            ScimRepository.User current = requireUser(p, userId);
            UserDraft draft = draftOf(current);
            change.accept(draft);
            requireUnused(ws, draft, userId);
            boolean active = draft.active == null ? current.active() : draft.active;
            ScimRepository.User updated = record(userId, draft, active);
            repository.updateUser(ws, updated);
            if (Boolean.FALSE.equals(draft.active)) {
                deprovision(p, updated);
            } else if (Boolean.TRUE.equals(draft.active) && workspaces.roleOf(ws, userId).isEmpty()) {
                join(p, userId);
                audit.append(ws, actor(p), "scim.user_reactivated", userId.toString(), Map.of("email", updated.email()));
            } else {
                audit.append(ws, actor(p), "scim.user_updated", userId.toString(), Map.of("email", updated.email()));
            }
            return requireUser(p, userId);
        });
    }

    void deleteUser(ScimPrincipal p, UUID userId) {
        write(p, () -> {
            deprovision(p, requireUser(p, userId));
            repository.deleteUser(p.workspaceId(), userId);
            return null;
        });
    }

    /** An existing member keeps the role it has; a new one gets the role of its groups, or viewer. */
    private void join(ScimPrincipal p, UUID userId) {
        UUID ws = p.workspaceId();
        if (workspaces.roleOf(ws, userId).isEmpty()) {
            Optional<Role> mapped = mappedRole(ws, userId);
            workspaces.addMember(ws, userId, mapped.orElse(Role.VIEWER).value());
            repository.setGroupDerivedRole(ws, userId, mapped.map(Role::value).orElse(null));
        }
    }

    /** Removes the membership and every credential that depends on it. Runs in the caller's transaction. */
    private void deprovision(ScimPrincipal p, ScimRepository.User user) {
        UUID ws = p.workspaceId();
        UUID userId = user.userId();
        repository.lockUser(userId);
        Role role = workspaces.roleOf(ws, userId).map(Role::parse).orElse(null);
        if (role == Role.OWNER) {
            throw ScimException.ownerImmutable();
        }
        boolean removed = workspaces.removeMember(ws, userId);
        int keys = apiKeys.revokeCreatedBy(ws, userId, "scim deprovisioned");
        int tokens = accessTokens.revokeForMember(ws, userId, "scim deprovisioned");
        int sessions = workspaces.membershipsOf(userId, null, 1).isEmpty() ? repository.endSessions(userId) : 0;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("email", user.email());
        details.put("membershipRemoved", removed);
        details.put("apiKeysRevoked", keys);
        details.put("accessTokensRevoked", tokens);
        details.put("sessionsEnded", sessions);
        audit.append(ws, actor(p), "scim.user_deprovisioned", userId.toString(), details);
    }

    // ---- groups -----------------------------------------------------------------------------------------------

    GroupWithMembers group(ScimPrincipal p, UUID id) {
        return read(p, () -> withMembers(p.workspaceId(), requireGroup(p.workspaceId(), id)));
    }

    Listed<GroupWithMembers> groups(ScimPrincipal p, String displayName, int offset, int limit) {
        return read(p, () -> new Listed<>(repository.groups(p.workspaceId(), displayName, offset, limit).stream()
                .map(g -> withMembers(p.workspaceId(), g)).toList(), repository.groupCount(p.workspaceId(), displayName)));
    }

    GroupWithMembers createGroup(ScimPrincipal p, GroupDraft draft) {
        requireName(draft);
        return write(p, () -> {
            UUID ws = p.workspaceId();
            requireUnusedName(ws, draft.displayName, null);
            UUID id = repository.insertGroup(ws, draft.displayName, draft.externalId);
            setMembers(p, id, Set.of(), draft.members);
            audit.append(ws, actor(p), "scim.group_created", id.toString(), Map.of("name", draft.displayName));
            return withMembers(ws, requireGroup(ws, id));
        });
    }

    GroupWithMembers updateGroup(ScimPrincipal p, UUID id, Consumer<GroupDraft> change) {
        return write(p, () -> {
            UUID ws = p.workspaceId();
            ScimRepository.Group current = requireGroup(ws, id);
            GroupDraft draft = new GroupDraft();
            draft.displayName = current.displayName();
            draft.externalId = current.externalId();
            repository.members(ws, id).forEach(m -> draft.members.add(m.userId()));
            Set<UUID> before = Set.copyOf(draft.members);
            change.accept(draft);
            requireName(draft);
            requireUnusedName(ws, draft.displayName, id);
            if (!draft.displayName.equals(current.displayName()) || !Objects.equals(draft.externalId, current.externalId())) {
                repository.updateGroup(ws, id, draft.displayName, draft.externalId);
            }
            setMembers(p, id, before, draft.members);
            audit.append(ws, actor(p), "scim.group_updated", id.toString(), Map.of("name", draft.displayName));
            return withMembers(ws, requireGroup(ws, id));
        });
    }

    void deleteGroup(ScimPrincipal p, UUID id) {
        write(p, () -> {
            UUID ws = p.workspaceId();
            ScimRepository.Group group = requireGroup(ws, id);
            List<UUID> members = repository.members(ws, id).stream().map(ScimRepository.Member::userId).toList();
            repository.deleteGroup(ws, id);
            recompute(ws, actor(p), members);
            audit.append(ws, actor(p), "scim.group_deleted", id.toString(), Map.of("name", group.displayName()));
            return null;
        });
    }

    /** Adds and removes what differs, then recomputes the role of exactly those users. */
    private void setMembers(ScimPrincipal p, UUID groupId, Set<UUID> before, Set<UUID> after) {
        UUID ws = p.workspaceId();
        Set<UUID> changed = new LinkedHashSet<>();
        for (UUID userId : after) {
            if (!before.contains(userId)) {
                if (repository.user(ws, userId).isEmpty()) {
                    throw ScimException.invalidValue("A group member is not a provisioned user.");
                }
                repository.addMember(ws, groupId, userId);
                changed.add(userId);
            }
        }
        for (UUID userId : before) {
            if (!after.contains(userId)) {
                repository.removeMember(ws, groupId, userId);
                changed.add(userId);
            }
        }
        recompute(ws, actor(p), changed);
    }

    // ---- roles ------------------------------------------------------------------------------------------------

    public List<GroupRole> groupRoles(WorkspaceContext ctx) {
        return tx.inWorkspace(ctx.id(), () -> repository.groups(ctx.id(), null, 0, 1000).stream()
                .map(g -> groupRole(ctx.id(), g)).toList());
    }

    /** Maps a group to viewer, operator or admin; {@code role} null removes the mapping. */
    public GroupRole setGroupRole(WorkspaceContext ctx, UUID groupId, String role) {
        if (role != null && (Role.parse(role) == null || Role.parse(role) == Role.OWNER)) {
            throw ApiException.validation("role", "Must be viewer, operator, admin or null.");
        }
        return tx.inWorkspace(ctx.id(), () -> {
            workspaces.lockMembers(ctx.id());
            ScimRepository.Group group = repository.group(ctx.id(), groupId)
                    .orElseThrow(() -> ApiException.notFound("SCIM group"));
            repository.setGroupRole(ctx.id(), groupId, role);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("name", group.displayName());
            details.put("role", role);
            audit.append(ctx.id(), "scim.group_role_mapped", groupId.toString(), details);
            recompute(ctx.id(), AuditActor.current(),
                    repository.members(ctx.id(), groupId).stream().map(ScimRepository.Member::userId).toList());
            return groupRole(ctx.id(), repository.group(ctx.id(), groupId).orElseThrow());
        });
    }

    private GroupRole groupRole(UUID ws, ScimRepository.Group g) {
        return new GroupRole(g.id(), g.displayName(), g.role(), repository.members(ws, g.id()).size());
    }

    /** The highest role mapped to any of the user's groups; empty if none is mapped. Never owner. */
    private Optional<Role> mappedRole(UUID ws, UUID userId) {
        return repository.groupsOf(ws, userId).stream().map(g -> Role.parse(g.role())).filter(Objects::nonNull)
                .max(Role::compareTo);
    }

    private void recompute(UUID ws, AuditActor actor, Collection<UUID> userIds) {
        for (UUID userId : userIds) {
            // A deactivated user, or one an admin removed by hand, is not added back by a group change.
            if (!repository.user(ws, userId).map(ScimRepository.User::active).orElse(false)) {
                continue;
            }
            Role current = workspaces.roleOf(ws, userId).map(Role::parse).orElse(null);
            if (current == null || current == Role.OWNER) {
                continue;
            }
            Optional<Role> mapped = mappedRole(ws, userId);
            // With no mapped group, a role a group gave goes back to viewer; a role set by hand stays.
            boolean fromGroups = repository.groupRole(ws, userId).filter(current.value()::equals).isPresent();
            Role wanted = mapped.orElse(fromGroups ? Role.VIEWER : current);
            repository.setGroupDerivedRole(ws, userId, mapped.map(Role::value).orElse(null));
            if (wanted != current) {
                workspaces.setRole(ws, userId, wanted.value());
                if (wanted.compareTo(current) < 0) {
                    apiKeys.revokeCreatedBy(ws, userId, "creator role lowered");
                }
                audit.append(ws, actor, "scim.role_changed", userId.toString(),
                        Map.of("from", current.value(), "to", wanted.value()));
            }
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private <T> T read(ScimPrincipal p, Supplier<T> work) {
        return tx.inWorkspace(p.workspaceId(), work);
    }

    private <T> T write(ScimPrincipal p, Supplier<T> work) {
        return tx.inWorkspace(p.workspaceId(), () -> {
            workspaces.lockMembers(p.workspaceId());
            return work.get();
        });
    }

    private static AuditActor actor(ScimPrincipal p) {
        return AuditActor.system(p.prefix());
    }

    private ScimRepository.User requireUser(ScimPrincipal p, UUID userId) {
        return repository.user(p.workspaceId(), userId).orElseThrow(() -> ScimException.notFound("User"));
    }

    private ScimRepository.Group requireGroup(UUID ws, UUID id) {
        return repository.group(ws, id).orElseThrow(() -> ScimException.notFound("Group"));
    }

    private GroupWithMembers withMembers(UUID ws, ScimRepository.Group g) {
        return new GroupWithMembers(g, repository.members(ws, g.id()));
    }

    private static void requireName(GroupDraft draft) {
        if (draft.displayName == null) {
            throw ScimException.invalidValue("displayName is required.");
        }
    }

    private void requireUnusedName(UUID ws, String displayName, UUID self) {
        if (repository.groups(ws, displayName, 0, 2).stream().anyMatch(g -> !g.id().equals(self))) {
            throw ScimException.uniqueness("A group with this displayName already exists.");
        }
    }

    private void requireUnused(UUID ws, UserDraft draft, UUID self) {
        if (draft.userName == null) {
            throw ScimException.invalidValue("userName is required.");
        }
        if (repository.users(ws, draft.userName, null, 0, 2).stream().anyMatch(u -> !u.userId().equals(self))) {
            throw ScimException.uniqueness("A user with this userName already exists.");
        }
        if (draft.externalId != null
                && repository.users(ws, null, draft.externalId, 0, 2).stream().anyMatch(u -> !u.userId().equals(self))) {
            throw ScimException.uniqueness("A user with this externalId already exists.");
        }
    }

    private static String accountName(UserDraft d) {
        String name = d.displayName;
        if (name == null) {
            name = d.formattedName;
        }
        if (name == null) {
            String joined = (Objects.toString(d.givenName, "") + " " + Objects.toString(d.familyName, "")).strip();
            name = joined.isEmpty() ? d.email.substring(0, d.email.indexOf('@')) : joined;
        }
        return name.codePointCount(0, name.length()) <= 100 ? name : name.substring(0, name.offsetByCodePoints(0, 100));
    }

    private static ScimRepository.User record(UUID userId, UserDraft d, boolean active) {
        return new ScimRepository.User(userId, d.userName, d.externalId, d.email, d.givenName, d.familyName,
                d.formattedName, d.displayName, active, null, null);
    }

    private static UserDraft draftOf(ScimRepository.User u) {
        UserDraft d = new UserDraft();
        d.userName = u.userName();
        d.externalId = u.externalId();
        d.email = u.email();
        d.givenName = u.givenName();
        d.familyName = u.familyName();
        d.formattedName = u.formattedName();
        d.displayName = u.displayName();
        return d;
    }
}
