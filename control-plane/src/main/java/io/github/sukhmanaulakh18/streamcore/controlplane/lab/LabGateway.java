package io.github.sukhmanaulakh18.streamcore.controlplane.lab;

import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.Cluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.ClusterConnection;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.SecurityConfigs;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.lab.CancellationToken;
import io.github.sukhmanaulakh18.streamcore.lab.LabCleanup;
import io.github.sukhmanaulakh18.streamcore.lab.LabReport;
import io.github.sukhmanaulakh18.streamcore.lab.LabRunRequest;
import io.github.sukhmanaulakh18.streamcore.lab.LabRunner;
import io.github.sukhmanaulakh18.streamcore.lab.ProgressListener;
import io.github.sukhmanaulakh18.streamcore.lab.Target;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * The single entry point from the control plane to the lab library (ADR-0014, ADR-0020). The library creates and
 * deletes topics and produces records, so nothing else in this package may call it: every path goes through
 * {@link #target}, which refuses a cluster that is not a sandbox. {@code WriteBoundaryTest} scans for this.
 */
@Component
public class LabGateway {
    /** The schema V5 creates for the lab's effects tables; the default effects connection uses it. */
    static final String EFFECTS_SCHEMA = "lab_effects";

    private final ClusterService clusters;
    private final StreamcoreProperties.Lab lab;
    private final Environment env;

    public LabGateway(ClusterService clusters, StreamcoreProperties properties, Environment env) {
        this.clusters = clusters;
        this.lab = properties.lab();
        this.env = env;
    }

    /** @throws ApiException 404 for an unknown cluster, 422 when it is not a sandbox */
    public Cluster requireSandbox(UUID workspaceId, UUID clusterId) {
        Cluster cluster = clusters.get(workspaceId, clusterId.toString());
        if (!cluster.isSandbox()) {
            throw ApiException.unprocessable("The reliability lab runs only against sandbox clusters, and cluster '"
                    + cluster.name() + "' is not one. An admin can mark a cluster as a sandbox in its settings.");
        }
        return cluster;
    }

    public boolean toxiproxyConfigured() {
        return lab.toxiproxyUrl() != null && !lab.toxiproxyUrl().isBlank();
    }

    /** 422 with a clear detail when dependency_failure cannot run: no Toxiproxy URL, or nothing answers there. */
    public void requireToxiproxy() {
        if (!toxiproxyConfigured()) {
            throw ApiException.unprocessable("The dependency_failure experiment needs Toxiproxy and none is configured "
                    + "(streamcore.lab.toxiproxy-url). Start it with 'docker compose --profile lab up -d toxiproxy' and "
                    + "set STREAMCORE_LAB_TOXIPROXY_URL.");
        }
        try {
            HttpResponse<Void> response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().send(
                    HttpRequest.newBuilder(URI.create(lab.toxiproxyUrl().replaceAll("/+$", "") + "/version"))
                            .timeout(Duration.ofSeconds(2)).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() / 100 == 2) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.io.IOException | IllegalArgumentException e) {
            // reported below
        }
        throw ApiException.unprocessable("The dependency_failure experiment needs Toxiproxy, which is configured but "
                + "does not answer. Start it with 'docker compose --profile lab up -d toxiproxy'.");
    }

    /** Runs one experiment. Re-checks the sandbox flag at run time: it may have been cleared since the request. */
    public LabReport run(UUID workspaceId, UUID clusterId, LabRunRequest request, ProgressListener progress,
            CancellationToken cancel) {
        return LabRunner.run(request, target(workspaceId, clusterId), progress, cancel);
    }

    /** Removes everything the lab left on a sandbox cluster and in the effects schema (startup recovery). */
    public LabCleanup.Result cleanup(UUID workspaceId, UUID clusterId, Duration olderThan) {
        return LabCleanup.cleanup(target(workspaceId, clusterId), olderThan, false, null);
    }

    private Target target(UUID workspaceId, UUID clusterId) {
        requireSandbox(workspaceId, clusterId);
        ClusterConnection connection = clusters.connection(workspaceId, clusterId.toString());
        Map<String, String> kafka = new LinkedHashMap<>();
        SecurityConfigs.build(connection).forEach((k, v) -> kafka.put(k, String.valueOf(v)));

        String url;
        String user;
        String password;
        if (lab.effectsJdbcUrl() != null && !lab.effectsJdbcUrl().isBlank()) {
            url = lab.effectsJdbcUrl();
            user = lab.effectsJdbcUser();
            password = lab.effectsJdbcPassword();
        } else {
            String base = env.getRequiredProperty("spring.datasource.url");
            url = base + (base.contains("?") ? "&" : "?") + "currentSchema=" + EFFECTS_SCHEMA;
            user = env.getRequiredProperty("spring.datasource.username");
            password = env.getRequiredProperty("spring.datasource.password");
        }
        Target.Toxiproxy toxiproxy = !toxiproxyConfigured() ? null
                : new Target.Toxiproxy(URI.create(lab.toxiproxyUrl()), lab.toxiproxyListenPort(),
                        lab.toxiproxyClientHost(),
                        lab.toxiproxyClientPort() == 0 ? lab.toxiproxyListenPort() : lab.toxiproxyClientPort(),
                        lab.toxiproxyUpstreamHost());
        return new Target(connection.bootstrapServers(), kafka, url, user, password, toxiproxy);
    }
}
