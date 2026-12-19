package io.github.sukhmanaulakh18.streamcore.controlplane.stream;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class StreamController {

    private final StreamService streams;

    public StreamController(StreamService streams) {
        this.streams = streams;
    }

    @GetMapping(path = "/api/v1/workspaces/{ws}/clusters/{clusterId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(
            @PathVariable String ws, @PathVariable String clusterId,
            @RequestParam(required = false) Integer intervalSeconds) {
        return streams.open(ws, clusterId, intervalSeconds);
    }
}
