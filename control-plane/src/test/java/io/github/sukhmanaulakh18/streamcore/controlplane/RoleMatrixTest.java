package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.ContractOps.Op;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ADR-0016: for every workspace operation in the contract and every role, 403 exactly when below the minimum. */
class RoleMatrixTest extends IntegrationTestBase {

    static String body(Op op) {
        return switch (op.operationId()) {
            case "updateMember", "createInvite" -> "{\"role\":\"viewer\"}";
            case "createApiKey" -> "{\"name\":\"x\",\"role\":\"viewer\"}";
            case "updateWorkspace", "updateCluster" -> "{\"name\":\"x\"}";
            case "createCluster" -> "{\"name\":\"matrix-" + System.nanoTime() + "\",\"bootstrapServers\":\"localhost:9092\"}";
            default -> op.method().equals("GET") ? null : "{}";
        };
    }

    @Test
    void responseIs403ExactlyWhenTheRoleIsBelowTheMinimum() throws Exception {
        Tenant t = newTenant();
        Map<String, Client> sessions = new LinkedHashMap<>();
        sessions.put("viewer", userIn(t.slug(), "viewer"));
        sessions.put("operator", userIn(t.slug(), "operator"));
        sessions.put("admin", userIn(t.slug(), "admin"));
        sessions.put("owner", t.owner());
        Map<String, Client> keys = new LinkedHashMap<>();
        for (String role : new String[] {"viewer", "operator", "admin"}) {
            keys.put(role, newClient().bearer(apiKey(sessions.get("admin"), t.slug(), role)));
        }

        int checked = 0;
        for (Op op : ContractOps.load()) {
            if (op.minRole() == null) {
                continue;
            }
            String path = ApiContractTest.Placeholders.path(op, Map.of("ws", t.slug()));
            Role min = Role.parse(op.minRole());
            for (var e : sessions.entrySet()) {
                assertRole(op, "session " + e.getKey(), e.getValue().send(op.method(), path, body(op)).status(),
                        !Role.parse(e.getKey()).atLeast(min));
                checked++;
            }
            for (var e : keys.entrySet()) {
                boolean forbidden = !Role.parse(e.getKey()).atLeast(min) || op.sessionOnly();
                assertRole(op, "key " + e.getKey(), e.getValue().send(op.method(), path, body(op)).status(), forbidden);
                checked++;
            }
        }
        assertThat(checked).isGreaterThan(150);
    }

    private static void assertRole(Op op, String who, int status, boolean forbidden) {
        if (forbidden) {
            assertThat(status).as(op.key() + " as " + who).isEqualTo(403);
        } else {
            assertThat(status).as(op.key() + " as " + who).isNotIn(401, 403);
        }
    }
}
