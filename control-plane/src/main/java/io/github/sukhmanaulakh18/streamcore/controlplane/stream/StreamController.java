package io.github.sukhmanaulakh18.streamcore.controlplane.stream;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceAccessInterceptor;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class StreamController {

    private final StreamService streams;

    private final WorkspaceAccessInterceptor access;

    public StreamController(StreamService streams, WorkspaceAccessInterceptor access) {
        this.streams = streams;
        this.access = access;
    }

    @MinRole(Role.VIEWER)
    @GetMapping(path = "/api/v1/workspaces/{ws}/clusters/{clusterId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(
            WorkspaceContext ctx, @PathVariable String clusterId,
            @RequestParam(required = false) Integer intervalSeconds, HttpServletRequest request) {
        return streams.open(ctx.id(), clusterId, intervalSeconds, access.continuingAccess(request, ctx));
    }
}
