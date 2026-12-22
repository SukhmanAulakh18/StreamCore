package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticReport;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticsService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Diagnostics of one cluster (ADR-0023): collect a report and read reports. */
@RestController
@RequestMapping("/api/v1/workspaces/{ws}/clusters/{clusterId}/diagnostics")
public class DiagnosticsController {
    private final DiagnosticsService diagnostics;

    public DiagnosticsController(DiagnosticsService diagnostics) {
        this.diagnostics = diagnostics;
    }

    @MinRole(Role.OPERATOR)
    @PostMapping
    public ResponseEntity<DiagnosticReport.Summary> start(WorkspaceContext ctx, @PathVariable String clusterId) {
        DiagnosticReport.Summary report = diagnostics.start(ctx, clusterId);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .location(URI.create("/api/v1/workspaces/" + ctx.slug() + "/clusters/" + report.clusterId()
                        + "/diagnostics/" + report.id()))
                .body(report);
    }

    @MinRole(Role.VIEWER)
    @GetMapping
    public Paging.Page<DiagnosticReport.Summary> list(WorkspaceContext ctx, @PathVariable String clusterId,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        return diagnostics.list(ctx.id(), clusterId, limit, cursor);
    }

    @MinRole(Role.VIEWER)
    @GetMapping("/{reportId}")
    public DiagnosticReport get(WorkspaceContext ctx, @PathVariable String clusterId, @PathVariable String reportId) {
        return diagnostics.get(ctx.id(), clusterId, reportId);
    }
}
