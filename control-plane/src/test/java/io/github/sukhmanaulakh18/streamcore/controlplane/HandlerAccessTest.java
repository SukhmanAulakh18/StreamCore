package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.SessionOnly;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.TokenAllowed;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.HashSet;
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
            "GET /api/v1/auth/identities",
            "POST /api/v1/auth/identities/{}/link",
            "DELETE /api/v1/auth/identities/{}",
            "GET /api/v1/auth/totp",
            "DELETE /api/v1/auth/totp",
            "POST /api/v1/auth/totp/enrolment",
            "POST /api/v1/auth/totp/enrolment/confirm",
            "POST /api/v1/auth/totp/recovery-codes",
            "GET /api/v1/me/second-factor/passkeys",
            "POST /api/v1/me/second-factor/passkeys",
            "POST /api/v1/me/second-factor/passkeys/options",
            "DELETE /api/v1/me/second-factor/passkeys/{}",
            "POST /api/v1/workspaces",
            "POST /api/v1/invites/{}",
            "PATCH /api/v1/workspaces/{}/members/{}",
            "PATCH /api/v1/me", "PATCH /api/v1/workspaces/{}", "DELETE /api/v1/workspaces/{}",
            "DELETE /api/v1/workspaces/{}/members/{}",
            "PATCH /api/v1/workspaces/{}/settings",
            "POST /api/v1/workspaces/{}/diagnostics/reports/{}/proposal/plan",
            "POST /api/v1/workspaces/{}/diagnostics/reports/{}/proposal/offset-reset",
            "POST /api/v1/workspaces/{}/diagnostics/reports/{}/proposal/dismiss",
            "GET /api/v1/workspaces/{}/invites",
            "POST /api/v1/workspaces/{}/invites",
            "DELETE /api/v1/workspaces/{}/invites/{}",
            "GET /api/v1/workspaces/{}/api-keys",
            "POST /api/v1/workspaces/{}/api-keys",
            "DELETE /api/v1/workspaces/{}/api-keys/{}",
            "GET /api/v1/workspaces/{}/tokens",
            "POST /api/v1/workspaces/{}/tokens",
            "DELETE /api/v1/workspaces/{}/tokens/{}",
            "POST /api/v1/workspaces/{}/webhooks",
            "PATCH /api/v1/workspaces/{}/webhooks/{}",
            "DELETE /api/v1/workspaces/{}/webhooks/{}",
            "GET /api/v1/workspaces/{}/scim/tokens",
            "POST /api/v1/workspaces/{}/scim/tokens",
            "DELETE /api/v1/workspaces/{}/scim/tokens/{}",
            "GET /api/v1/workspaces/{}/scim/group-roles",
            "PUT /api/v1/workspaces/{}/scim/group-roles");

    /** Handlers without a role that access tokens may still call. */
    private static final Set<String> TOKEN_ALLOWED = Set.of("GET /api/v1/workspaces");

    /** Session-only in the contract without the annotation: the handler answers a key 401 itself. */
    private static final String ME = "GET /api/v1/me";

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mapping;

    /**
     * Handlers whose response can contain an event, so payload content. Each must hide it below the workspace's payload
     * role (ADR-0026); add one here only together with that and a test in {@code GuardrailsApiTest}.
     */
    private static final Set<String> RETURNS_EVENTS = Set.of(
            "GET /api/v1/workspaces/{}/clusters/{}/topics/{}/events",
            "GET /api/v1/workspaces/{}/replays",
            "POST /api/v1/workspaces/{}/replays",
            "GET /api/v1/workspaces/{}/replays/{}",
            "POST /api/v1/workspaces/{}/replays/{}/approve",
            "POST /api/v1/workspaces/{}/replays/{}/reject",
            "POST /api/v1/workspaces/{}/replays/{}/cancel",
            // Tested in ProposalApiTest.
            "POST /api/v1/workspaces/{}/diagnostics/reports/{}/proposal/plan");

    /**
     * Handlers outside the REST contract (/api and /health). They have no {@link MinRole}, so each needs its own access
     * rule and tests: {@code POST /mcp} takes access tokens only and checks roles per tool ({@code McpTest});
     * {@code /scim/v2} takes SCIM tokens only ({@code ScimTest}).
     */
    private static final Set<String> OUTSIDE_THE_CONTRACT = Set.of("POST /mcp",
            "GET /scim/v2/ServiceProviderConfig", "GET /scim/v2/ResourceTypes", "GET /scim/v2/ResourceTypes/{name}",
            "GET /scim/v2/Schemas", "GET /scim/v2/Schemas/{id}",
            "GET /scim/v2/Users", "POST /scim/v2/Users", "GET /scim/v2/Users/{id}", "PUT /scim/v2/Users/{id}",
            "PATCH /scim/v2/Users/{id}", "DELETE /scim/v2/Users/{id}",
            "GET /scim/v2/Groups", "POST /scim/v2/Groups", "GET /scim/v2/Groups/{id}", "PUT /scim/v2/Groups/{id}",
            "PATCH /scim/v2/Groups/{id}", "DELETE /scim/v2/Groups/{id}",
            // The contract itself (ApiDescriptionTest).
            "GET /openapi.yaml");

    @Test
    void theOnlyHandlersOutsideTheContractAreMcpScimAndTheContractItself() {
        Set<String> found = new TreeSet<>();
        mapping.getHandlerMethods().forEach((info, handler) -> info.getPatternValues().forEach(path -> {
            if (!path.startsWith("/api/") && !path.startsWith("/health/")) {
                info.getMethodsCondition().getMethods().forEach(m -> found.add(m.name() + " " + path));
            }
        }));
        assertThat(found).containsExactlyInAnyOrderElementsOf(OUTSIDE_THE_CONTRACT);
    }

    @Test
    void onlyTheListedHandlersReturnEvents() {
        Set<String> found = new TreeSet<>();
        mapping.getHandlerMethods().forEach((info, handler) -> info.getPatternValues().forEach(path -> {
            if (path.startsWith("/api/") && reachesEvent(handler.getMethod().getGenericReturnType(), new HashSet<>())) {
                info.getMethodsCondition().getMethods().forEach(m ->
                        found.add(m.name() + " " + path.replaceAll("\\{[^}/]*}", "{}")));
            }
        }));
        assertThat(found).containsExactlyInAnyOrderElementsOf(RETURNS_EVENTS);
    }

    /** Follows type arguments and record components, which covers how response bodies are declared here. */
    private static boolean reachesEvent(Type type, Set<Type> seen) {
        if (!seen.add(type)) {
            return false;
        }
        if (type instanceof ParameterizedType p) {
            return reachesEvent(p.getRawType(), seen)
                    || Arrays.stream(p.getActualTypeArguments()).anyMatch(a -> reachesEvent(a, seen));
        }
        if (type instanceof Class<?> c) {
            return c == Dtos.Event.class || c.isRecord()
                    && Arrays.stream(c.getRecordComponents()).anyMatch(r -> reachesEvent(r.getGenericType(), seen));
        }
        return false;
    }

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
