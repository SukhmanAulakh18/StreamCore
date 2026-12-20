package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabDtos.Catalogue;
import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabDtos.Create;
import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabDtos.Run;
import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The reliability lab (ADR-0020): the experiment catalogue and runs against sandbox clusters. */
@RestController
@RequestMapping("/api/v1/workspaces/{ws}/lab")
public class LabController {
    private final LabService lab;

    public LabController(LabService lab) {
        this.lab = lab;
    }

    @MinRole(Role.VIEWER)
    @GetMapping("/experiments")
    public Catalogue experiments() {
        return lab.catalogue();
    }

    @MinRole(Role.VIEWER)
    @GetMapping("/runs")
    public Paging.Page<Run> list(WorkspaceContext ctx, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return lab.list(ctx.id(), limit, cursor);
    }

    @MinRole(Role.OPERATOR)
    @PostMapping("/runs")
    public ResponseEntity<Run> start(WorkspaceContext ctx, @RequestBody Create body) {
        Run run = lab.start(ctx, body);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .location(URI.create("/api/v1/workspaces/" + ctx.slug() + "/lab/runs/" + run.id())).body(run);
    }

    @MinRole(Role.VIEWER)
    @GetMapping("/runs/{runId}")
    public Run get(WorkspaceContext ctx, @PathVariable String runId) {
        return lab.get(ctx.id(), runId);
    }

    @MinRole(Role.OPERATOR)
    @PostMapping("/runs/{runId}/cancel")
    public Run cancel(WorkspaceContext ctx, @PathVariable String runId) {
        return lab.cancel(ctx, runId);
    }
}
