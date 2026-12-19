package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.yaml.snakeyaml.Yaml;

/** docs/api/openapi.yaml is the contract: the running app must map exactly its (method, path) pairs. */
class ApiContractTest extends IntegrationTestBase {

    private static final Set<String> METHODS = Set.of("get", "post", "put", "patch", "delete");

    @Autowired
    private RequestMappingHandlerMapping mapping;

    @Test
    void everyContractOperationIsMappedAndNothingElseUnderApiOrHealth() throws IOException {
        Set<String> contract = new TreeSet<>();
        try (var in = Files.newInputStream(Path.of(System.getProperty("openapi.path")))) {
            Map<String, Object> doc = new Yaml().load(in);
            @SuppressWarnings("unchecked")
            Map<String, Map<String, Object>> paths = (Map<String, Map<String, Object>>) doc.get("paths");
            paths.forEach((path, item) -> item.keySet().stream().filter(METHODS::contains)
                    .forEach(m -> contract.add(m.toUpperCase() + " " + normalize(path))));
        }
        assertThat(contract).hasSize(14);

        Set<String> mapped = new TreeSet<>();
        for (RequestMappingInfo info : mapping.getHandlerMethods().keySet()) {
            Set<String> patterns = info.getPathPatternsCondition().getPatternValues();
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            for (String pattern : patterns) {
                if (pattern.startsWith("/api/") || pattern.startsWith("/health/")) {
                    assertThat(methods).as(pattern).isNotEmpty();
                    methods.forEach(m -> mapped.add(m.name() + " " + normalize(pattern)));
                }
            }
        }
        assertThat(mapped).isEqualTo(contract);
    }

    private static String normalize(String path) {
        return path.replaceAll("\\{[^}/]*}", "{}");
    }
}
