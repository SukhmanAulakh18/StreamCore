package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.ContractOps.Op;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * docs/api/openapi.yaml is the contract: the running app must map exactly its (method, path) pairs under /api and
 * /health. {@code POST /mcp} is JSON-RPC, not part of the REST contract (docs/mcp; {@code HandlerAccessTest}).
 */
class ApiContractTest extends IntegrationTestBase {

    @Autowired
    private RequestMappingHandlerMapping mapping;

    private Map<String, HandlerMethod> mapped() {
        Map<String, HandlerMethod> out = new HashMap<>();
        mapping.getHandlerMethods().forEach((info, handler) -> {
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            for (String pattern : info.getPathPatternsCondition().getPatternValues()) {
                if (pattern.startsWith("/api/") || pattern.startsWith("/health/")) {
                    assertThat(methods).as(pattern).isNotEmpty();
                    methods.forEach(m -> out.put(m.name() + " " + pattern.replaceAll("\\{[^}/]*}", "{}"), handler));
                }
            }
        });
        return out;
    }

    @Test
    void everyContractOperationIsMappedAndNothingElseUnderApiOrHealth() throws IOException {
        Set<String> contract = new TreeSet<>();
        ContractOps.load().forEach(op -> contract.add(op.key()));
        assertThat(contract).hasSize(99);
        assertThat(new TreeSet<>(mapped().keySet())).isEqualTo(contract);
    }

    @Test
    void handlerMinRoleEqualsTheContractsMinRoleForEveryOperation() throws IOException {
        Map<String, HandlerMethod> mapped = mapped();
        for (Op op : ContractOps.load()) {
            MinRole annotation = mapped.get(op.key()).getMethodAnnotation(MinRole.class);
            assertThat(annotation == null ? null : annotation.value().value()).as(op.key()).isEqualTo(op.minRole());
        }
    }

    @Test
    void everyNonPublicOperationReturns401WithoutCredentials() throws IOException {
        Client anonymous = newClient();
        for (Op op : ContractOps.load()) {
            Response r = anonymous.send(op.method(), Placeholders.path(op), op.method().equals("GET") ? null : "{}");
            if (op.isPublic()) {
                assertThat(r.status()).as(op.key()).isNotIn(401, 403);
            } else {
                assertThat(r.status()).as(op.key()).isEqualTo(401);
                assertThat(r.header("Content-Type")).as(op.key()).startsWith("application/problem+json");
            }
        }
    }

    /** Path parameters replaced by placeholders of the right shape. */
    static final class Placeholders {
        static String path(Op op) {
            return path(op, Map.of());
        }

        static String path(Op op, Map<String, String> values) {
            String p = op.path();
            if (op.operationId().equals("browseEvents")) {
                p += "?partition=0";
            }
            for (String name : List.of("ws", "clusterId", "topic", "groupId", "userId", "inviteId", "keyId", "tokenId", "token", "replayId", "offsetResetId", "runId", "reportId", "webhookId",
                    "providerId", "identityId", "id")) {
                String v = values.getOrDefault(name, switch (name) {
                    case "ws" -> "no-such-ws";
                    case "token" -> "x".repeat(30);
                    case "topic", "groupId" -> "some-name";
                    default -> "00000000-0000-4000-8000-000000000001";
                });
                p = p.replace("{" + name + "}", v);
            }
            return p;
        }
    }

}
