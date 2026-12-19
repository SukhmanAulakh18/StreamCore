package io.github.sukhmanaulakh18.streamcore.controlplane.web;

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
    public Paging.Page<Cluster> list(
            @PathVariable String ws, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return clusters.list(ws, limit, cursor);
    }

    @PostMapping
    public ResponseEntity<Cluster> create(@PathVariable String ws, @RequestBody ClusterCreate body) {
        Cluster created = clusters.create(ws, body);
        return ResponseEntity.created(URI.create("/api/v1/workspaces/" + ws + "/clusters/" + created.id())).body(created);
    }

    @GetMapping("/{clusterId}")
    public Cluster get(@PathVariable String ws, @PathVariable String clusterId) {
        return clusters.get(ws, clusterId);
    }

    @PatchMapping("/{clusterId}")
    public Cluster update(@PathVariable String ws, @PathVariable String clusterId, @RequestBody ClusterUpdate body) {
        return clusters.update(ws, clusterId, body);
    }

    @DeleteMapping("/{clusterId}")
    public ResponseEntity<Void> delete(@PathVariable String ws, @PathVariable String clusterId) {
        clusters.delete(ws, clusterId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{clusterId}/test-connection")
    public ConnectionTest testConnection(@PathVariable String ws, @PathVariable String clusterId) {
        return connections.test(ws, clusterId);
    }
}
