package io.github.sukhmanaulakh18.streamcore.engine.server;

import io.github.sukhmanaulakh18.streamcore.engine.broker.Broker;
import io.github.sukhmanaulakh18.streamcore.engine.broker.BrokerConfig;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

/** Runs the experimental engine server. No authentication, no TLS: keep it on loopback. */
public final class ServerMain {
    private ServerMain() {}

    public static void main(String[] args) throws Exception {
        String dataDir = null;
        int port = 7171;
        String host = "127.0.0.1";
        try {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--data-dir" -> dataDir = args[++i];
                    case "--port" -> port = Integer.parseInt(args[++i]);
                    case "--host" -> host = args[++i];
                    default -> throw new IllegalArgumentException("unknown argument " + args[i]);
                }
            }
            if (dataDir == null) throw new IllegalArgumentException("--data-dir is required");
        } catch (RuntimeException e) {
            System.err.println("error: " + (e instanceof ArrayIndexOutOfBoundsException ? "missing value" : e.getMessage()));
            System.err.println("usage: ServerMain --data-dir <path> [--port <n>] [--host <h>]");
            System.exit(2);
            return;
        }
        Broker broker = Broker.open(Path.of(dataDir), BrokerConfig.defaults());
        StreamCoreServer server = StreamCoreServer.start(broker, ServerConfig.defaults().withHost(host).withPort(port));
        CountDownLatch done = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                server.shutdown(Duration.ofSeconds(10));
                broker.close();
                System.out.println("StreamCore engine stopped cleanly");
            } catch (Exception e) {
                System.err.println("shutdown failed: " + e);
            } finally {
                done.countDown();
            }
        }, "streamcore-shutdown"));
        System.out.println("StreamCore engine (experimental) listening on " + server.host() + ":" + server.port());
        done.await();
    }
}
