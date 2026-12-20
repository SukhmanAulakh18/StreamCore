package io.github.sukhmanaulakh18.streamcore.controlplane;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.Yaml;

/** The implemented operations of docs/api/openapi.yaml (all but {@link #PENDING_TAGS}), the contract the tests are generated from. */
final class ContractOps {

    private static final Set<String> METHODS = Set.of("get", "post", "put", "patch", "delete");

    /**
     * Operations with one of these tags are in the contract but not implemented yet, so every generated test (route
     * mapping, min role, 401, role matrix) leaves them out. Remove when the lab endpoints land (milestone 5.3).
     * Nothing else is skipped.
     */
    static final Set<String> PENDING_TAGS = Set.of("lab");

    /** {@code minRole} is null for operations without x-streamcore-min-role. */
    record Op(String method, String path, String operationId, String minRole, boolean isPublic, boolean sessionOnly,
            Map<String, Object> raw) {
        String key() {
            return method + " " + path.replaceAll("\\{[^}/]*}", "{}");
        }
    }

    private ContractOps() {}

    @SuppressWarnings("unchecked")
    static List<Op> load() throws IOException {
        Map<String, Object> doc;
        try (var in = Files.newInputStream(Path.of(System.getProperty("openapi.path")))) {
            doc = new Yaml().load(in);
        }
        Map<String, Map<String, Object>> paths = (Map<String, Map<String, Object>>) doc.get("paths");
        List<Op> ops = new ArrayList<>();
        paths.forEach((path, item) -> item.forEach((m, v) -> {
            if (!METHODS.contains(m)) {
                return;
            }
            Map<String, Object> op = (Map<String, Object>) v;
            List<String> tags = (List<String>) op.getOrDefault("tags", List.of());
            if (tags.stream().anyMatch(PENDING_TAGS::contains)) {
                return;
            }
            List<Map<String, Object>> security = (List<Map<String, Object>>) op.get("security");
            boolean isPublic = security != null && security.isEmpty();
            boolean sessionOnly = security != null && !security.isEmpty()
                    && security.stream().allMatch(s -> s.keySet().equals(Set.of("session")));
            ops.add(new Op(m.toUpperCase(), path, (String) op.get("operationId"), (String) op.get("x-streamcore-min-role"),
                    isPublic, sessionOnly, op));
        }));
        return ops;
    }
}
