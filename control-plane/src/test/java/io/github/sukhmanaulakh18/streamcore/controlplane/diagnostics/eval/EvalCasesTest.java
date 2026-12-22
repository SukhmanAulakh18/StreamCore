package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EvalCasesTest {

    private static final String ID = "single-dlq-inflow";

    @TempDir
    Path directory;

    @Test
    void theCommittedSetLoadsAndCoversEveryGroup() {
        EvalCases.CaseSet set = EvalCases.v1();

        assertThat(set.cases()).extracting(EvalCases.Case::group).containsOnly(EvalCases.GROUPS.toArray(String[]::new));
        assertThat(set.cases()).filteredOn(c -> c.group().equals("injection")).hasSize(3);
        assertThat(set.cases()).extracting(c -> c.expected().primary()).contains("other", "none");
    }

    @Test
    void aBadCaseIsNamed() throws IOException, URISyntaxException {
        Path source = Path.of(getClass().getResource("/diagnostics-eval/v1/" + ID + ".json").toURI());
        String good = Files.readString(source);
        Files.writeString(directory.resolve("manifest.json"), "{\"version\":\"v1\",\"cases\":[\"" + ID + "\"]}");

        rejects(good.replace("\"topic\": \"orders.dlq\"", "\"topic\": \"nowhere\""), "is not in the snapshot");
        rejects(good.replace("\"primary\": \"dlq-inflow\"", "\"primary\": \"gremlins\""), "lists its primary");
        rejects(good.replace("\"causes\": [", "\"causes\": [\"gremlins\", "), "unknown category");
        rejects(good.replace("\"brokerCount\"", "\"brokers\""), "snapshot does not match");
        rejects("{", "cannot be read as JSON");
    }

    private void rejects(String content, String reason) throws IOException {
        Files.writeString(directory.resolve(ID + ".json"), content);

        assertThatThrownBy(() -> EvalCases.load(directory)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(ID + ".json").hasMessageContaining(reason);
    }
}
