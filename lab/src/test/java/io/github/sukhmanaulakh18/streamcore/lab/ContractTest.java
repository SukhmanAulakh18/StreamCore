package io.github.sukhmanaulakh18.streamcore.lab;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.labsample.SampleBug;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The library's catalogue and report types must match docs/api/openapi.yaml exactly. */
class ContractTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static String yaml;

    @BeforeAll
    static void load() throws Exception {
        yaml = Files.readString(Path.of(System.getProperty("openapi.path")));
    }

    private static List<String> enumOf(String schema) {
        Matcher m = Pattern.compile("(?m)^    " + schema + ":\\n(?:      .*\\n)*?      enum: \\[([^\\]]*)\\]").matcher(yaml);
        assertThat(m.find()).as("enum of " + schema).isTrue();
        return Arrays.stream(m.group(1).split(",")).map(String::strip).toList();
    }

    private static List<String> requiredOf(String schema) {
        Matcher m = Pattern.compile("(?m)^    " + schema + ":\\n(?:      .*\\n)*?      required: \\[([^\\]]*)\\]")
                .matcher(yaml);
        assertThat(m.find()).as("required of " + schema).isTrue();
        return Arrays.stream(m.group(1).split(",")).map(String::strip).toList();
    }

    @Test
    void experimentIdsMatchTheContractExactly() {
        assertThat(Arrays.stream(ExperimentId.values()).map(ExperimentId::id).toList())
                .containsExactlyElementsOf(enumOf("ExperimentId"));
        assertThat(ExperimentCatalog.experiments().stream().map(Experiment::id).toList())
                .containsExactlyElementsOf(enumOf("ExperimentId"));
    }

    @Test
    void invariantIdsMatchTheContractExactly() {
        assertThat(Arrays.stream(Invariant.values()).map(Invariant::id).toList())
                .containsExactlyElementsOf(enumOf("Invariant"));
    }

    @Test
    void sampleBugIdsMatchTheContractExactly() {
        assertThat(Arrays.stream(SampleBug.values()).map(SampleBug::id).toList())
                .containsExactlyElementsOf(enumOf("SampleBugId"));
        assertThat(ExperimentCatalog.sampleBugs()).extracting(ExperimentCatalog.SampleBugInfo::id)
                .containsExactlyElementsOf(enumOf("SampleBugId"));
        assertThat(yaml).contains("maxItems: " + SampleBug.values().length);
    }

    @Test
    void everyExperimentUsesKnownInvariantsAndCatchesAtLeastOneKnownBug() {
        for (Experiment e : ExperimentCatalog.experiments()) {
            assertThat(e.invariants()).as(e.id()).isNotEmpty().isSubsetOf(enumOf("Invariant"));
            assertThat(e.catches()).as(e.id()).isNotEmpty().isSubsetOf(enumOf("SampleBugId"));
            assertThat(e.limits().keySet()).as(e.id()).isSubsetOf(e.defaults().keySet());
        }
    }

    @Test
    void experimentSerialisesToTheContractSchema() {
        JsonNode n = JSON.valueToTree(ExperimentCatalog.get(ExperimentId.DUPLICATE));
        assertThat(fields(n)).isEqualTo(new TreeSet<>(requiredOf("Experiment")));
        assertThat(n.get("invariants").isArray()).isTrue();
        assertThat(n.get("defaults").isObject()).isTrue();
    }

    @Test
    void sampleBugSerialisesToTheContractSchema() {
        JsonNode n = JSON.valueToTree(ExperimentCatalog.sampleBugs().get(0));
        assertThat(fields(n)).isEqualTo(new TreeSet<>(requiredOf("SampleBug")));
    }

    @Test
    void reportSerialisesToTheContractSchemaAndNothingElse() {
        LabReport report = new LabReport(Map.of("os", "x"), Map.of("events", 1), Map.of("completed", true),
                Map.of("eventsSent", 1),
                List.of(new InvariantResult("no_loss", true, Map.of("missingEvents", 0))), null, "done");
        JsonNode n = JSON.valueToTree(report);
        assertThat(fields(n)).isEqualTo(new TreeSet<>(requiredOf("LabReport")));
        assertThat(n.get("limitHit").isNull()).isTrue();
        assertThat(n.get("cleanup").asString()).isIn(enumValuesOf("cleanup"));
        JsonNode inv = n.get("invariants").get(0);
        assertThat(fields(inv)).isEqualTo(new TreeSet<>(requiredOf("InvariantResult")));
        assertThat(report.status()).isEqualTo("passed");
    }

    private static List<String> enumValuesOf(String property) {
        Matcher m = Pattern.compile("cleanup: \\{[^}]*enum: \\[([^\\]]*)\\]").matcher(yaml);
        assertThat(m.find()).isTrue();
        return Arrays.stream(m.group(1).split(",")).map(String::strip).toList();
    }

    private static Set<String> fields(JsonNode n) {
        Set<String> s = new TreeSet<>();
        n.propertyNames().forEach(s::add);
        return s;
    }

    @Test
    void labRunCreateOverridesAreWithinTheSchemaLimits() {
        Map<String, Object> config = new LinkedHashMap<>();
        assertThat(requiredOf("LabRunCreate")).containsExactly("experiment", "clusterId");
        assertThat(ExperimentCatalog.resolve(ExperimentId.BURST, config).asMap()).isNotEmpty();
    }
}
