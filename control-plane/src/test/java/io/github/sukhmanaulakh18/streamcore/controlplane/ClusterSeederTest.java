package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterSeeder;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties.SeedCluster;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ClusterSeederTest extends IntegrationTestBase {

    @Autowired
    ClusterSeeder seeder;

    @BeforeEach
    void clean() {
        cleanClusters();
    }

    private int count(String name) {
        return (int) clusterCount("name = '" + name + "'");
    }

    @Test
    void registersSeedOnceAndSkipsInvalidAndDisallowedOnes() {
        List<SeedCluster> seeds = List.of(
                new SeedCluster("seeded", "kafka:9092", false),
                new SeedCluster("evil", "169.254.169.254:9092", false),
                new SeedCluster("broken", "not a host", false));

        seeder.seed(seeds);
        seeder.seed(seeds);

        assertThat(count("seeded")).isEqualTo(1);
        assertThat(count("evil")).isZero();
        assertThat(count("broken")).isZero();
    }

    @Test
    void existingClusterWithTheSameNameIsNotChanged() {
        post(CLUSTERS, "{\"name\":\"seeded\",\"bootstrapServers\":\"localhost:9092\"}");

        seeder.seed(List.of(new SeedCluster("seeded", "kafka:9092", false)));

        String bootstrap = ownerTx(workspaceId("local"), j -> j.sql("select bootstrap_servers from clusters where name = 'seeded'")
                .query(String.class).single());
        assertThat(bootstrap).isEqualTo("localhost:9092");
    }

    @Test
    void aSeedIsASandboxOnlyWhenItSaysSo() {
        seeder.seed(List.of(new SeedCluster("seeded-sb", "kafka:9092", true), new SeedCluster("seeded-plain", "kafka:9092", false)));

        assertThat(clusterCount("name = 'seeded-sb' and is_sandbox")).isEqualTo(1);
        assertThat(clusterCount("name = 'seeded-plain' and not is_sandbox")).isEqualTo(1);
    }
}
