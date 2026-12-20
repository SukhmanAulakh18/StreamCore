package io.github.sukhmanaulakh18.streamcore.loadgen;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LoadGenIntegrationTest {
    @TempDir Path tmp;

    private Path runWorkload(String workload, String name) throws Exception {
        Path out = tmp.resolve(name);
        Config c = Config.parse(new String[] {"--embedded-server", tmp.resolve("data-" + name).toString(), "--workload", workload,
                "--rate", "100", "--connections", "2", "--duration", "2s", "--warmup", "500ms", "--partitions", "2",
                "--create-topic", "--out", out.toString()});
        assertThat(LoadGen.run(c)).isTrue();
        return out;
    }

    private static long successes(String json) {
        return Long.parseLong(json.replaceAll("(?s).*\"successes\": (\\d+).*", "$1"));
    }

    @Test
    void produceWorkloadWritesOutputFiles() throws Exception {
        Path out = runWorkload("produce", "p");
        assertThat(out.resolve("latency-corrected.hlog")).exists().isNotEmptyFile();
        assertThat(out.resolve("latency-uncorrected.hlog")).exists().isNotEmptyFile();
        String json = Files.readString(out.resolve("summary.json"));
        for (String field : new String[] {"\"config\"", "\"environment\"", "\"latencyCorrected\"", "\"latencyUncorrected\"", "\"p50\"",
                "\"p90\"", "\"p99\"", "\"p99.9\"", "\"p99.99\"", "\"max\"", "\"successes\"", "\"errors\"", "\"rejections\"",
                "\"achievedRatePerSecond\"", "\"saturated\"", "\"targetRatePerSecond\""}) {
            assertThat(json).contains(field);
        }
        // 100 req/s for 2 s measured: about 200 requests, all succeed at this low rate.
        assertThat(successes(json)).isBetween(150L, 210L);
        assertThat(json).contains("\"errors\": 0").contains("\"rejections\": 0").contains("\"saturated\": false");
    }

    @Test
    void fetchWorkloadSucceeds() throws Exception {
        String json = Files.readString(runWorkload("fetch", "f").resolve("summary.json"));
        assertThat(successes(json)).isPositive();
        assertThat(json).contains("\"errors\": 0");
    }

    @Test
    void mixedWorkloadSucceeds() throws Exception {
        String json = Files.readString(runWorkload("mixed", "m").resolve("summary.json"));
        assertThat(successes(json)).isPositive();
        assertThat(json).contains("\"errors\": 0");
    }
}
