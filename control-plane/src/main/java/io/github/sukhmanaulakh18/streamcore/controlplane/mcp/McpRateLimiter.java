package io.github.sukhmanaulakh18.streamcore.controlplane.mcp;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** A fixed one-minute window of MCP requests per access token. */
// shortcut: per instance; a multi-instance deployment needs a shared limiter
@Component
class McpRateLimiter {

    private static final Duration WINDOW = Duration.ofMinutes(1);
    private static final int PRUNE_ABOVE = 10_000;

    private record Window(Instant start, int count) {}

    private final Map<UUID, Window> windows = new ConcurrentHashMap<>();
    private final Clock clock;
    private final int limit;

    McpRateLimiter(Clock clock, @Value("${streamcore.mcp.requests-per-minute:60}") int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("streamcore.mcp.requests-per-minute must be at least 1");
        }
        this.clock = clock;
        this.limit = limit;
    }

    /** Counts one request. Returns 0 if it is allowed, else the seconds until the token may try again. */
    long acquire(UUID tokenId) {
        Instant now = clock.instant();
        if (windows.size() > PRUNE_ABOVE) {
            windows.values().removeIf(w -> !now.isBefore(w.start().plus(WINDOW)));
        }
        Window window = windows.compute(tokenId, (id, old) -> old == null || !now.isBefore(old.start().plus(WINDOW))
                ? new Window(now, 1) : new Window(old.start(), Math.min(old.count(), limit) + 1));
        if (window.count() <= limit) {
            return 0;
        }
        return Math.max(1, Duration.between(now, window.start().plus(WINDOW)).toSeconds());
    }
}
