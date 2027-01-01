package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.CallerAuthentication;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.SessionService;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.sso.OidcProviders;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/**
 * The single place that resolves {@code {ws}} (a slug) to a workspace id and the caller's effective role, and enforces
 * {@link MinRole} and {@link SessionOnly} before any controller runs (ADR-0016). A caller that is not a member, or an
 * API key of another workspace, gets 404 so slugs cannot be probed; a member below the minimum gets 403. A personal
 * access token used on another workspace gets 403.
 */
@Component
public class WorkspaceAccessInterceptor implements HandlerInterceptor {

    static final String ATTRIBUTE = WorkspaceAccessInterceptor.class.getName() + ".context";

    private final WorkspaceRepository workspaces;

    private final SessionService sessions;
    private final OidcProviders providers;
    private final AuditLog audit;
    private final WorkspaceTx tx;

    public WorkspaceAccessInterceptor(WorkspaceRepository workspaces, SessionService sessions, OidcProviders providers,
            AuditLog audit, WorkspaceTx tx) {
        this.workspaces = workspaces;
        this.sessions = sessions;
        this.providers = providers;
        this.audit = audit;
        this.tx = tx;
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method) || request.getDispatcherType() != DispatcherType.REQUEST) {
            return true;
        }
        MinRole minRole = method.getMethodAnnotation(MinRole.class);
        refuseTokens(request, method, minRole);
        boolean sessionOnly = method.hasMethodAnnotation(SessionOnly.class);
        if (minRole == null && !sessionOnly) {
            return true;
        }
        Caller caller = CallerAuthentication.current().orElseThrow(ApiException::unauthorized);
        if (sessionOnly && caller instanceof Caller.Key) {
            throw ApiException.forbidden("This operation needs a console session, not an API key.");
        }
        if (minRole == null) {
            return true;
        }
        Map<String, String> variables = (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        String slug = variables == null ? null : variables.get("ws");
        if (slug == null) {
            throw new IllegalStateException("@MinRole handler without a {ws} path variable: " + method);
        }
        WorkspaceContext context = resolve(slug, caller, request);
        if (!context.role().atLeast(minRole.value())) {
            throw ApiException.forbidden("Your role (" + context.role().value() + ") is below the required "
                    + minRole.value().value() + ".");
        }
        request.setAttribute(ATTRIBUTE, context);
        return true;
    }

    private boolean throughProvider(HttpSession session) {
        String method = sessions.methodOf(session);
        return method.startsWith(SessionService.OIDC_PREFIX)
                && providers.find(method.substring(SessionService.OIDC_PREFIX.length())).isPresent();
    }

    /** A TOTP or recovery code, or a single sign-on session, whose second factor is the provider's job. */
    private boolean secondFactor(HttpSession session) {
        String mfa = sessions.mfaOf(session);
        return mfa.equals(SessionService.TOTP) || mfa.equals(SessionService.RECOVERY)
                || mfa.equals(SessionService.PASSKEY) || throughProvider(session);
    }

    /**
     * For a response that outlives its request: whether this caller may still receive data from the workspace. A user
     * (by session or access token) loses that with the membership; a member's session also when single sign-on or a
     * second factor becomes required and the session does not meet it. An API key belongs to the workspace, not to a
     * membership.
     */
    public BooleanSupplier continuingAccess(HttpServletRequest request, WorkspaceContext context) {
        UUID userId = switch (context.caller()) {
            case Caller.User user -> user.id();
            case Caller.Token token -> token.userId();
            case Caller.Key key -> null;
        };
        if (userId == null) {
            return () -> true;
        }
        UUID id = context.id();
        boolean session = context.caller() instanceof Caller.User && context.role() != Role.OWNER;
        boolean sso = !session || throughProvider(request.getSession(false));
        boolean mfa = !session || secondFactor(request.getSession(false));
        return () -> workspaces.roleOf(id, userId).isPresent()
                && (sso && mfa || workspaces.guardrails(id)
                        .map(g -> (sso || !g.requireSso()) && (mfa || !g.requireMfa())).orElse(false));
    }

    /**
     * In a workspace that requires single sign-on (ADR-0029), a session needs a configured provider behind it. Owners
     * keep password access so a provider outage cannot lock a workspace; each such session is audited once.
     */
    private void requireSso(HttpServletRequest request, WorkspaceContext context) {
        HttpSession session = request.getSession(false);
        if (throughProvider(session)) {
            return;
        }
        if (context.role() != Role.OWNER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "sso-required", "Single sign-on required",
                    "This workspace requires single sign-on. Sign out and sign in with your identity provider.", List.of());
        }
        breakGlass(session, context, "workspace.sso_break_glass", "sc.breakGlass.");
    }

    /** As {@link #requireSso}, for a workspace that requires a second factor: the same owner fallback. */
    private void requireMfa(HttpServletRequest request, WorkspaceContext context) {
        HttpSession session = request.getSession(false);
        if (secondFactor(session)) {
            return;
        }
        if (context.role() != Role.OWNER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "mfa-required", "Second factor required",
                    "This workspace requires a second factor. Set one up on your Account page, or sign out and sign in"
                            + " with it.", List.of());
        }
        breakGlass(session, context, "workspace.mfa_break_glass", "sc.mfaBreakGlass.");
    }

    private void breakGlass(HttpSession session, WorkspaceContext context, String action, String key) {
        String audited = key + context.id();
        if (session != null && session.getAttribute(audited) == null) {
            String method = sessions.methodOf(session);
            tx.inTransaction(() -> {
                audit.append(context.id(), action, context.slug(), Map.of("method", method));
                return null;
            });
            session.setAttribute(audited, Boolean.TRUE);
        }
    }

    /**
     * Access tokens are default-deny outside a workspace: they reach handlers with a {@link MinRole}, plus those marked
     * {@link TokenAllowed}, and never a {@link SessionOnly} one.
     */
    private static void refuseTokens(HttpServletRequest request, HandlerMethod method, MinRole minRole) {
        if (!(CallerAuthentication.current().orElse(null) instanceof Caller.Token)
                || !request.getRequestURI().startsWith("/api/")) {
            return;
        }
        if (method.hasMethodAnnotation(SessionOnly.class)
                || (minRole == null && !method.hasMethodAnnotation(TokenAllowed.class))) {
            throw ApiException.forbidden("This operation is not available to access tokens.");
        }
    }

    private WorkspaceContext resolve(String slug, Caller caller, HttpServletRequest request) {
        switch (caller) {
            case Caller.User user -> {
                Optional<WorkspaceRepository.Resolved> found = workspaces.resolveForUser(slug, user.id());
                if (found.isEmpty() || found.get().role() == null) {
                    throw ApiException.notFound("Workspace");
                }
                var context = new WorkspaceContext(found.get().workspace().id(), slug, Role.parse(found.get().role()), caller);
                if (found.get().requireSso()) {
                    requireSso(request, context);
                }
                if (found.get().requireMfa()) {
                    requireMfa(request, context);
                }
                return context;
            }
            case Caller.Token token -> {
                // 403 whether or not the slug exists, so a token cannot probe for workspaces.
                Workspace ws = workspaces.findBySlug(slug).filter(w -> w.id().equals(token.workspaceId()))
                        .orElseThrow(() -> ApiException.forbidden("The access token is for another workspace."));
                return new WorkspaceContext(ws.id(), slug, token.role(), caller);
            }
            case Caller.Key key -> {
                Workspace ws = workspaces.findBySlug(slug).orElseThrow(() -> ApiException.notFound("Workspace"));
                if (!ws.id().equals(key.workspaceId())) {
                    throw ApiException.notFound("Workspace");
                }
                return new WorkspaceContext(ws.id(), slug, key.role(), caller);
            }
        }
    }
}
