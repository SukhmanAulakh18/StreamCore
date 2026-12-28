package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.TotpRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.sso.OidcProviders;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Reads and changes the workspace guardrails (ADR-0026). Who may change them is the controller's rule. */
@Service
public class WorkspaceSettingsService {

    private static final String ONE_ADMIN = "This workspace has only one admin or owner, so production replays they plan "
            + "cannot be approved until a second admin joins.";

    private final WorkspaceRepository repository;
    private final WorkspaceTx tx;
    private final AuditLog audit;

    private final OidcProviders providers;
    private final TotpRepository secondFactors;

    public WorkspaceSettingsService(WorkspaceRepository repository, WorkspaceTx tx, AuditLog audit,
            OidcProviders providers, TotpRepository secondFactors) {
        this.secondFactors = secondFactors;
        this.providers = providers;
        this.repository = repository;
        this.tx = tx;
        this.audit = audit;
    }

    public WorkspaceSettings get(UUID workspaceId) {
        WorkspaceRepository.Guardrails g = guardrails(workspaceId);
        boolean warn = g.requireSecondApprover() && repository.adminCount(workspaceId) < 2;
        return new WorkspaceSettings(g.requireSecondApprover(), g.payloadMinRole(), g.requireSso(),
                g.requireMfa(), g.modelProposals(), warn ? ONE_ADMIN : null);
    }

    /** A null argument leaves that setting as it is. */
    public WorkspaceSettings update(WorkspaceContext ctx, Boolean requireSecondApprover, String payloadMinRole,
            Boolean requireSso, Boolean requireMfa, Boolean modelProposals) {
        if (requireSecondApprover == null && payloadMinRole == null && requireSso == null && requireMfa == null
                && modelProposals == null) {
            throw ApiException.validation("requireSecondApprover",
                    "Give requireSecondApprover, payloadMinRole, requireSso, requireMfa or modelProposals.");
        }
        if (Boolean.TRUE.equals(requireSso) && !providers.enabled()) {
            throw ApiException.validation("requireSso", "No single sign-on provider is configured.");
        }
        if (payloadMinRole != null && Role.parse(payloadMinRole) == null) {
            throw ApiException.validation("payloadMinRole", "Must be one of viewer, operator, admin, owner.");
        }
        tx.inTransaction(() -> {
            WorkspaceRepository.Guardrails old = repository.lockGuardrails(ctx.id());
            boolean second = requireSecondApprover == null ? old.requireSecondApprover() : requireSecondApprover;
            String minRole = payloadMinRole == null ? old.payloadMinRole() : payloadMinRole;
            Map<String, Object> changes = new LinkedHashMap<>();
            if (second != old.requireSecondApprover()) {
                changes.put("requireSecondApprover", Map.of("from", old.requireSecondApprover(), "to", second));
            }
            if (!minRole.equals(old.payloadMinRole())) {
                changes.put("payloadMinRole", Map.of("from", old.payloadMinRole(), "to", minRole));
            }
            boolean sso = requireSso == null ? old.requireSso() : requireSso;
            if (sso != old.requireSso()) {
                changes.put("requireSso", Map.of("from", old.requireSso(), "to", sso));
            }
            boolean mfa = requireMfa == null ? old.requireMfa() : requireMfa;
            if (mfa != old.requireMfa()) {
                // An owner without one of their own would be working on break-glass access from the first request.
                if (mfa && !(ctx.caller() instanceof Caller.User user && secondFactors.isActive(user.id()))) {
                    throw ApiException.conflict("Set up a second factor on your Account page before requiring one.");
                }
                changes.put("requireMfa", Map.of("from", old.requireMfa(), "to", mfa));
            }
            boolean proposals = modelProposals == null ? old.modelProposals() : modelProposals;
            if (proposals != old.modelProposals()) {
                changes.put("modelProposals", Map.of("from", old.modelProposals(), "to", proposals));
            }
            if (!changes.isEmpty()) {
                repository.setGuardrails(ctx.id(), second, minRole, sso, mfa, proposals);
                audit.append(ctx.id(), "workspace.settings_changed", ctx.slug(), changes);
            }
            return null;
        });
        return get(ctx.id());
    }

    public boolean requiresSecondApprover(UUID workspaceId) {
        return guardrails(workspaceId).requireSecondApprover();
    }

    public boolean modelProposals(UUID workspaceId) {
        return guardrails(workspaceId).modelProposals();
    }

    /** Whether the caller's role may see record keys, values and header values. */
    public boolean payloadsVisible(WorkspaceContext ctx) {
        return ctx.role().atLeast(Role.parse(guardrails(ctx.id()).payloadMinRole()));
    }

    private WorkspaceRepository.Guardrails guardrails(UUID workspaceId) {
        return repository.guardrails(workspaceId).orElseThrow(() -> ApiException.notFound("Workspace"));
    }
}
