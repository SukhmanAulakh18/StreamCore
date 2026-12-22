package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.Cluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterCreate;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterUpdate;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.ConnectionService;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.ConnectionTest;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/workspaces/{ws}/clusters")
public class ClusterController {

    private final ClusterService clusters;
    private final ConnectionService connections;

    public ClusterController(ClusterService clusters, ConnectionService connections) {
        this.clusters = clusters;
        this.connections = connections;
    }

    @GetMapping
    @MinRole(Role.VIEWER)
    public Paging.Page<Cluster> list(
            WorkspaceContext ctx, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return clusters.list(ctx.id(), limit, cursor);
    }

    @PostMapping
    @MinRole(Role.ADMIN)
    public ResponseEntity<Cluster> create(WorkspaceContext ctx, @RequestBody ClusterCreate body) {
        if (ctx.caller() instanceof Caller.Token && Boolean.TRUE.equals(body.isSandbox())) {
            throw sandboxNeedsSession();
        }
        Cluster created = clusters.create(ctx.id(), body);
        return ResponseEntity.created(URI.create("/api/v1/workspaces/" + ctx.slug() + "/clusters/" + created.id())).body(created);
    }

    @GetMapping("/{clusterId}")
    @MinRole(Role.VIEWER)
    public Cluster get(WorkspaceContext ctx, @PathVariable String clusterId) {
        return clusters.get(ctx.id(), clusterId);
    }

    @PatchMapping("/{clusterId}")
    @MinRole(Role.ADMIN)
    public Cluster update(WorkspaceContext ctx, @PathVariable String clusterId, @RequestBody ClusterUpdate body) {
        if (ctx.caller() instanceof Caller.Token && (body.isSandbox() != null
                || changesConnection(body) && clusters.get(ctx.id(), clusterId).isSandbox())) {
            throw sandboxNeedsSession();
        }
        return clusters.update(ctx.id(), clusterId, body);
    }

    private static boolean changesConnection(ClusterUpdate body) {
        return body.bootstrapServers() != null || body.securityProtocol() != null || body.credentials() != null
                || body.clearCredentials() != null;
    }

    /**
     * The sandbox flag decides whether a replay needs a human confirmation, so a token may neither set it nor repoint
     * a sandbox cluster at other brokers (ADR-0024).
     */
    private static ApiException sandboxNeedsSession() {
        return ApiException.forbidden("Marking a cluster as a sandbox, or changing the connection of a sandbox cluster, "
                + "is not available to access tokens.");
    }

    @DeleteMapping("/{clusterId}")
    @MinRole(Role.ADMIN)
    public ResponseEntity<Void> delete(WorkspaceContext ctx, @PathVariable String clusterId) {
        clusters.delete(ctx.id(), clusterId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{clusterId}/test-connection")
    @MinRole(Role.ADMIN)
    public ConnectionTest testConnection(WorkspaceContext ctx, @PathVariable String clusterId) {
        return connections.test(ctx.id(), clusterId);
    }
}
