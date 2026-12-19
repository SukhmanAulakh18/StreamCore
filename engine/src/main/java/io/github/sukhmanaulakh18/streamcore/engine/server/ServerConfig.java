package io.github.sukhmanaulakh18.streamcore.engine.server;

import java.time.Duration;

/**
 * Settings of {@link StreamCoreServer}.
 *
 * @param host            address to bind. Loopback by default because the protocol has no authentication or TLS yet
 * @param port            TCP port; 0 picks an ephemeral port
 * @param maxConnections  simultaneous connections; further connections are closed immediately
 * @param maxFrameBytes   largest request frame accepted; bounds per-connection memory
 * @param idleTimeout     a connection with no request for this long is closed
 * @param requestTimeout  longest a single produce may wait for its write
 * @param maxFetchBytes   upper bound applied to the maxBytes of every fetch
 */
public record ServerConfig(
        String host,
        int port,
        int maxConnections,
        int maxFrameBytes,
        Duration idleTimeout,
        Duration requestTimeout,
        int maxFetchBytes) {

    public ServerConfig {
        if (host == null || host.isBlank()) throw new IllegalArgumentException("host is required");
        if (port < 0 || port > 65535) throw new IllegalArgumentException("port must be in [0, 65535]");
        if (maxConnections < 1) throw new IllegalArgumentException("maxConnections must be >= 1");
        if (maxFetchBytes < 1) throw new IllegalArgumentException("maxFetchBytes must be >= 1");
        if (maxFrameBytes <= maxFetchBytes) throw new IllegalArgumentException("maxFrameBytes must exceed maxFetchBytes");
        if (idleTimeout == null || idleTimeout.isZero() || idleTimeout.isNegative()
                || idleTimeout.toMillis() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("idleTimeout must be positive and fit in an int of milliseconds");
        }
        if (requestTimeout == null || requestTimeout.isZero() || requestTimeout.isNegative()) {
            throw new IllegalArgumentException("requestTimeout must be positive");
        }
    }

    public static ServerConfig defaults() {
        return new ServerConfig("127.0.0.1", 7171, 256, 2 << 20, Duration.ofSeconds(60), Duration.ofSeconds(30), 1 << 20);
    }

    public ServerConfig withHost(String v) {
        return new ServerConfig(v, port, maxConnections, maxFrameBytes, idleTimeout, requestTimeout, maxFetchBytes);
    }

    public ServerConfig withPort(int v) {
        return new ServerConfig(host, v, maxConnections, maxFrameBytes, idleTimeout, requestTimeout, maxFetchBytes);
    }

    public ServerConfig withMaxConnections(int v) {
        return new ServerConfig(host, port, v, maxFrameBytes, idleTimeout, requestTimeout, maxFetchBytes);
    }

    public ServerConfig withMaxFrameBytes(int v) {
        return new ServerConfig(host, port, maxConnections, v, idleTimeout, requestTimeout, maxFetchBytes);
    }

    public ServerConfig withIdleTimeout(Duration v) {
        return new ServerConfig(host, port, maxConnections, maxFrameBytes, v, requestTimeout, maxFetchBytes);
    }

    public ServerConfig withRequestTimeout(Duration v) {
        return new ServerConfig(host, port, maxConnections, maxFrameBytes, idleTimeout, v, maxFetchBytes);
    }

    public ServerConfig withMaxFetchBytes(int v) {
        return new ServerConfig(host, port, maxConnections, maxFrameBytes, idleTimeout, requestTimeout, v);
    }
}
