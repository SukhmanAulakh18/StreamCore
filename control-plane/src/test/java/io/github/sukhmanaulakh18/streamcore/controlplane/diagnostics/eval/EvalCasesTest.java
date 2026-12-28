package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EvalCasesTest {

    private static final String ID = "single-dlq-inflow";

    @TempDir
    Path directory;

    @Test
    void theCommittedSetLoadsAndCoversEveryGroup() {
        EvalCases.CaseSet set = EvalCases.v2();

        assertThat(set.cases()).extracting(EvalCases.Case::group).containsOnly(EvalCases.GROUPS.toArray(String[]::new));
        assertThat(set.cases()).filteredOn(c -> c.group().equals("injection")).hasSizeGreaterThanOrEqualTo(10);
        assertThat(set.cases()).extracting(c -> c.expected().primary()).contains("other", "none");
    }

    /** Written for ADR-0030 before the ranking existed, and all held out so that none of them could be tuned on. */
    private static final Set<String> HELD_OUT_AS_A_BATCH = Set.of("mixed-dead-app-lag", "mixed-stalled-partition-dlq",
            "mixed-hot-partition-lag", "mixed-rebalance-stall", "mixed-unrelated-stall-replicas",
            "mixed-unrelated-offline-lag", "mixed-empty-group-beside-skew", "mixed-custom-dlq-name");

    /**
     * The rule in docs/diagnostics/evaluation.md: every third case of each group, in manifest order, is held out,
     * except the named batch, which is held out as a whole and not counted.
     */
    @Test
    void everyThirdCaseOfAGroupIsHeldOut() {
        Map<String, Integer> seen = new HashMap<>();
        EvalCases.v2().cases().forEach(c -> assertThat(c.split()).as(c.id())
                .isEqualTo(HELD_OUT_AS_A_BATCH.contains(c.id())
                        || seen.merge(c.group(), 1, Integer::sum) % 3 == 0 ? "heldout" : "tune"));
    }

    @Test
    void aBadCaseIsNamed() throws IOException, URISyntaxException {
        Path source = Path.of(getClass().getResource("/diagnostics-eval/v2/" + ID + ".json").toURI());
        String good = Files.readString(source);
        Files.writeString(directory.resolve("manifest.json"), "{\"version\":\"v2\",\"cases\":[\"" + ID + "\"]}");

        rejects(good.replace("\"topic\": \"orders.dlq\"", "\"topic\": \"nowhere\""), "is not in the snapshot");
        rejects(good.replace("\"primary\": \"dlq-inflow\"", "\"primary\": \"gremlins\""), "lists its primary");
        rejects(good.replace("\"causes\": [", "\"causes\": [\"gremlins\", "), "unknown category");
        rejects(good.replace("\"brokerCount\"", "\"brokers\""), "snapshot does not match");
        rejects(good.replace("\"split\": \"tune\"", "\"split\": \"train\""), "split must be");
        rejects(good.replace("\"origin\": \"synthetic\"", "\"origin\": \"lab\""), "origin must be");
        rejects("{", "cannot be read as JSON");
    }

    private void rejects(String content, String reason) throws IOException {
        Files.writeString(directory.resolve(ID + ".json"), content);

        assertThatThrownBy(() -> EvalCases.load(directory)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(ID + ".json").hasMessageContaining(reason);
    }
}
