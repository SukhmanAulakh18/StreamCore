package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.CallerAuthentication;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.Optional;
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

    public WorkspaceAccessInterceptor(WorkspaceRepository workspaces) {
        this.workspaces = workspaces;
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
        WorkspaceContext context = resolve(slug, caller);
        if (!context.role().atLeast(minRole.value())) {
            throw ApiException.forbidden("Your role (" + context.role().value() + ") is below the required "
                    + minRole.value().value() + ".");
        }
        request.setAttribute(ATTRIBUTE, context);
        return true;
    }

    /**
     * Access tokens are default-deny outside a workspace: they reach handlers with a {@link MinRole}, plus those marked
     * {@link TokenAllowed}, and never a {@link SessionOnly} or {@link NoAccessToken} one.
     */
    private static void refuseTokens(HttpServletRequest request, HandlerMethod method, MinRole minRole) {
        if (!(CallerAuthentication.current().orElse(null) instanceof Caller.Token)
                || !request.getRequestURI().startsWith("/api/")) {
            return;
        }
        if (method.hasMethodAnnotation(SessionOnly.class) || method.hasMethodAnnotation(NoAccessToken.class)
                || (minRole == null && !method.hasMethodAnnotation(TokenAllowed.class))) {
            throw ApiException.forbidden("This operation is not available to access tokens.");
        }
    }

    private WorkspaceContext resolve(String slug, Caller caller) {
        switch (caller) {
            case Caller.User user -> {
                Optional<WorkspaceRepository.Resolved> found = workspaces.resolveForUser(slug, user.id());
                if (found.isEmpty() || found.get().role() == null) {
                    throw ApiException.notFound("Workspace");
                }
                return new WorkspaceContext(found.get().workspace().id(), slug, Role.parse(found.get().role()), caller);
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
