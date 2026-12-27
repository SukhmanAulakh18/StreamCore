package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.SessionOnly;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.TokenAllowed;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** The access annotations on every handler match the table here and docs/api/openapi.yaml, so neither drifts silently. */
class HandlerAccessTest extends IntegrationTestBase {

    /** Operations an API key (and an access token) gets 403 on. Change it only together with the docs. */
    private static final Set<String> SESSION_ONLY = Set.of(
            "POST /api/v1/auth/logout",
            "POST /api/v1/auth/password",
            "POST /api/v1/workspaces",
            "POST /api/v1/invites/{}",
            "PATCH /api/v1/workspaces/{}/members/{}",
            "DELETE /api/v1/workspaces/{}/members/{}",
            "GET /api/v1/workspaces/{}/invites",
            "POST /api/v1/workspaces/{}/invites",
            "DELETE /api/v1/workspaces/{}/invites/{}",
            "GET /api/v1/workspaces/{}/api-keys",
            "POST /api/v1/workspaces/{}/api-keys",
            "DELETE /api/v1/workspaces/{}/api-keys/{}",
            "GET /api/v1/workspaces/{}/tokens",
            "POST /api/v1/workspaces/{}/tokens",
            "DELETE /api/v1/workspaces/{}/tokens/{}");

    /** Handlers without a role that access tokens may still call. */
    private static final Set<String> TOKEN_ALLOWED = Set.of("GET /api/v1/workspaces");

    /** Session-only in the contract without the annotation: the handler answers a key 401 itself. */
    private static final String ME = "GET /api/v1/me";

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mapping;

    @Test
    void handlerAnnotationsMatchTheDocumentedAccess() throws Exception {
        Map<String, HandlerMethod> handlers = new LinkedHashMap<>();
        mapping.getHandlerMethods().forEach((info, handler) -> info.getPatternValues().forEach(path -> {
            if (path.startsWith("/api/")) {
                info.getMethodsCondition().getMethods().forEach(m ->
                        handlers.put(m.name() + " " + path.replaceAll("\\{[^}/]*}", "{}"), handler));
            }
        }));
        Set<String> sessionOnly = new TreeSet<>();
        Set<String> tokenAllowed = new TreeSet<>();
        handlers.forEach((key, handler) -> {
            if (handler.hasMethodAnnotation(SessionOnly.class)) {
                sessionOnly.add(key);
            }
            if (handler.hasMethodAnnotation(TokenAllowed.class)) {
                tokenAllowed.add(key);
            }
        });
        assertThat(sessionOnly).containsExactlyInAnyOrderElementsOf(SESSION_ONLY);
        assertThat(tokenAllowed).containsExactlyInAnyOrderElementsOf(TOKEN_ALLOWED);

        Set<String> contractSessionOnly = new TreeSet<>();
        for (ContractOps.Op op : ContractOps.load()) {
            if (op.sessionOnly()) {
                contractSessionOnly.add(op.key());
            }
            HandlerMethod handler = handlers.get(op.key());
            if (handler != null) {
                MinRole min = handler.getMethodAnnotation(MinRole.class);
                assertThat(min == null ? null : min.value().value()).as(op.key()).isEqualTo(op.minRole());
            }
        }
        Set<String> expected = new TreeSet<>(SESSION_ONLY);
        expected.add(ME);
        assertThat(contractSessionOnly).isEqualTo(expected);
    }
}
