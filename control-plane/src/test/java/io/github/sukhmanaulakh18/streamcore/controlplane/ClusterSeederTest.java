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
        jdbc.sql("delete from clusters").update();
    }

    private int count(String name) {
        return jdbc.sql("select count(*) from clusters where name = ?").param(name).query(Integer.class).single();
    }

    @Test
    void registersSeedOnceAndSkipsInvalidAndDisallowedOnes() {
        List<SeedCluster> seeds = List.of(
                new SeedCluster("seeded", "kafka:9092"),
                new SeedCluster("evil", "169.254.169.254:9092"),
                new SeedCluster("broken", "not a host"));

        seeder.seed(seeds);
        seeder.seed(seeds);

        assertThat(count("seeded")).isEqualTo(1);
        assertThat(count("evil")).isZero();
        assertThat(count("broken")).isZero();
    }

    @Test
    void existingClusterWithTheSameNameIsNotChanged() {
        post(CLUSTERS, "{\"name\":\"seeded\",\"bootstrapServers\":\"localhost:9092\"}");

        seeder.seed(List.of(new SeedCluster("seeded", "kafka:9092")));

        assertThat(jdbc.sql("select bootstrap_servers from clusters where name = 'seeded'")
                .query(String.class).single()).isEqualTo("localhost:9092");
    }
}
