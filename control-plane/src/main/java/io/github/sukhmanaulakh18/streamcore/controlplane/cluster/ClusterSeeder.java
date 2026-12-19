package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties.SeedCluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Registers {@code streamcore.seed-clusters} in workspace {@code local} at startup. Goes through
 * {@link ClusterService#create}, so every seed is validated and checked against the host allowlist like an API
 * request. A name that already exists is left alone; an invalid or disallowed seed is logged and skipped.
 */
@Component
public class ClusterSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ClusterSeeder.class);

    private final ClusterService clusters;
    private final StreamcoreProperties properties;

    public ClusterSeeder(ClusterService clusters, StreamcoreProperties properties) {
        this.clusters = clusters;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        seed(properties.seedClusters());
    }

    public void seed(List<SeedCluster> seeds) {
        for (SeedCluster seed : seeds == null ? List.<SeedCluster>of() : seeds) {
            try {
                clusters.create(ClusterService.LOCAL_WORKSPACE,
                        new ClusterCreate(seed.name(), seed.bootstrapServers(), null));
            } catch (ApiException e) {
                if (e.status().isSameCodeAs(HttpStatus.CONFLICT)) {
                    log.info("Seed cluster '{}' already exists; leaving it as is", seed.name());
                } else {
                    log.warn("Skipping seed cluster '{}': {}", seed.name(), e.title());
                }
            }
        }
    }
}
