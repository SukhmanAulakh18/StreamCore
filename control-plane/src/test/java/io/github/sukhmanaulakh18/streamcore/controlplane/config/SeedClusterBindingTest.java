package io.github.sukhmanaulakh18.streamcore.controlplane.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** Docker Compose passes seeds as environment variables; the sandbox flag must bind from them and default to false. */
class SeedClusterBindingTest {

    private static StreamcoreProperties bind(Map<String, Object> env) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", env));
        return Binder.get(environment).bind("streamcore", StreamcoreProperties.class)
                .get();
    }

    @Test
    void sandboxBindsFromAnEnvironmentVariableAndDefaultsToFalse() {
        StreamcoreProperties p = bind(Map.of(
                "STREAMCORE_SEEDCLUSTERS_0_NAME", "local-compose",
                "STREAMCORE_SEEDCLUSTERS_0_BOOTSTRAPSERVERS", "kafka:9092",
                "STREAMCORE_SEEDCLUSTERS_0_SANDBOX", "true",
                "STREAMCORE_SEEDCLUSTERS_1_NAME", "other",
                "STREAMCORE_SEEDCLUSTERS_1_BOOTSTRAPSERVERS", "kafka:9093"));

        assertThat(p.seedClusters()).hasSize(2);
        assertThat(p.seedClusters().get(0).sandbox()).isTrue();
        assertThat(p.seedClusters().get(1).sandbox()).isFalse();
        assertThat(p.replay().lease().toSeconds()).isEqualTo(30);
        assertThat(p.replay().renewEvery().toSeconds()).isEqualTo(10);
        assertThat(p.replay().checkpointRecords()).isEqualTo(1000);
        assertThat(p.replay().checkpointInterval().toSeconds()).isEqualTo(5);
        assertThat(p.replay().approvalWindow().toHours()).isEqualTo(24);
    }

    @Test
    void dottedPropertiesBindToo() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("props", Map.of(
                "streamcore.seed-clusters[0].name", "a",
                "streamcore.seed-clusters[0].bootstrap-servers", "kafka:9092",
                "streamcore.seed-clusters[0].sandbox", "true")));
        StreamcoreProperties p = Binder.get(environment)
                .bind("streamcore", StreamcoreProperties.class).get();
        assertThat(p.seedClusters().get(0).sandbox()).isTrue();
    }
}
