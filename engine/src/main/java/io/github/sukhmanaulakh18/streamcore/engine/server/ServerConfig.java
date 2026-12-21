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
 * @param frameTimeout    once the first byte of a request frame has arrived, the whole frame must arrive within this
 *                        total time, or the connection is closed (defeats clients that trickle one byte at a time)
 * @param writeTimeout    a response write that makes no progress to completion within this time closes the connection
 *                        (defeats clients that stop reading)
 */
public record ServerConfig(
        String host,
        int port,
        int maxConnections,
        int maxFrameBytes,
        Duration idleTimeout,
        Duration requestTimeout,
        int maxFetchBytes,
        Duration frameTimeout,
        Duration writeTimeout) {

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
        if (frameTimeout == null || frameTimeout.isZero() || frameTimeout.isNegative()) {
            throw new IllegalArgumentException("frameTimeout must be positive");
        }
        if (writeTimeout == null || writeTimeout.isZero() || writeTimeout.isNegative()) {
            throw new IllegalArgumentException("writeTimeout must be positive");
        }
    }

    public static ServerConfig defaults() {
        return new ServerConfig("127.0.0.1", 7171, 256, 2 << 20, Duration.ofSeconds(60), Duration.ofSeconds(30), 1 << 20,
                Duration.ofSeconds(30), Duration.ofSeconds(30));
    }

    public ServerConfig withHost(String v) {
        return new ServerConfig(v, port, maxConnections, maxFrameBytes, idleTimeout, requestTimeout, maxFetchBytes, frameTimeout, writeTimeout);
    }

    public ServerConfig withPort(int v) {
        return new ServerConfig(host, v, maxConnections, maxFrameBytes, idleTimeout, requestTimeout, maxFetchBytes, frameTimeout, writeTimeout);
    }

    public ServerConfig withMaxConnections(int v) {
        return new ServerConfig(host, port, v, maxFrameBytes, idleTimeout, requestTimeout, maxFetchBytes, frameTimeout, writeTimeout);
    }

    public ServerConfig withMaxFrameBytes(int v) {
        return new ServerConfig(host, port, maxConnections, v, idleTimeout, requestTimeout, maxFetchBytes, frameTimeout, writeTimeout);
    }

    public ServerConfig withIdleTimeout(Duration v) {
        return new ServerConfig(host, port, maxConnections, maxFrameBytes, v, requestTimeout, maxFetchBytes, frameTimeout, writeTimeout);
    }

    public ServerConfig withRequestTimeout(Duration v) {
        return new ServerConfig(host, port, maxConnections, maxFrameBytes, idleTimeout, v, maxFetchBytes, frameTimeout, writeTimeout);
    }

    public ServerConfig withMaxFetchBytes(int v) {
        return new ServerConfig(host, port, maxConnections, maxFrameBytes, idleTimeout, requestTimeout, v, frameTimeout, writeTimeout);
    }

    public ServerConfig withFrameTimeout(Duration v) {
        return new ServerConfig(host, port, maxConnections, maxFrameBytes, idleTimeout, requestTimeout, maxFetchBytes, v, writeTimeout);
    }

    public ServerConfig withWriteTimeout(Duration v) {
        return new ServerConfig(host, port, maxConnections, maxFrameBytes, idleTimeout, requestTimeout, maxFetchBytes, frameTimeout, v);
    }
}
