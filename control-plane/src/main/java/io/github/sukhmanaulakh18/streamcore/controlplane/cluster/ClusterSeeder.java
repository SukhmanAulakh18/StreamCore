package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties.SeedCluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.util.List;
import java.util.UUID;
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
    private final WorkspaceRepository workspaces;

    public ClusterSeeder(ClusterService clusters, StreamcoreProperties properties, WorkspaceRepository workspaces) {
        this.clusters = clusters;
        this.properties = properties;
        this.workspaces = workspaces;
    }

    @Override
    public void run(ApplicationArguments args) {
        seed(properties.seedClusters());
    }

    public void seed(List<SeedCluster> seeds) {
        if (seeds == null || seeds.isEmpty()) {
            return;
        }
        // V2 keeps the 'local' workspace; a database that somehow lacks it gets it back.
        UUID local = workspaces.findBySlug("local")
                .or(() -> workspaces.insert("local", "Local")).orElseThrow().id();
        for (SeedCluster seed : seeds) {
            try {
                clusters.create(local,
                        new ClusterCreate(seed.name(), seed.bootstrapServers(), null, null, seed.sandbox()));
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
