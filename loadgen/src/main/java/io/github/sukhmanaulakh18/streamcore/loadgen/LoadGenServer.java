package io.github.sukhmanaulakh18.streamcore.loadgen;

import io.github.sukhmanaulakh18.streamcore.engine.broker.Broker;
import io.github.sukhmanaulakh18.streamcore.engine.broker.BrokerConfig;
import io.github.sukhmanaulakh18.streamcore.engine.log.FlushPolicy;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.server.ServerConfig;
import io.github.sukhmanaulakh18.streamcore.engine.server.StreamCoreServer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;

/**
 * Starts the engine server as its own process with a chosen flush policy, for measurements where the load generator
 * must not share a JVM with the server. The engine's own {@code ServerMain} has no flush-policy option (it uses the
 * default, EVERY_APPEND). Usage: {@code LoadGenServer --data-dir <dir> [--port 7171] [--flush-policy OS_PAGE_CACHE]}.
 */
public final class LoadGenServer {
    private LoadGenServer() {}

    public static void main(String[] args) throws Exception {
        String dir = null;
        int port = 7171;
        FlushPolicy policy = FlushPolicy.OS_PAGE_CACHE;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--data-dir" -> dir = args[++i];
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--flush-policy" -> policy = FlushPolicy.valueOf(args[++i].toUpperCase(Locale.ROOT));
                default -> throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }
        if (dir == null) throw new IllegalArgumentException("--data-dir is required");
        Broker broker = Broker.open(Path.of(dir), BrokerConfig.defaults().withLogConfig(LogConfig.defaults().withFlushPolicy(policy)));
        StreamCoreServer server = StreamCoreServer.start(broker, ServerConfig.defaults().withPort(port));
        CountDownLatch done = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                server.shutdown(Duration.ofSeconds(10));
                broker.close();
            } catch (Exception e) {
                System.err.println("shutdown failed: " + e);
            } finally {
                done.countDown();
            }
        }));
        System.out.println("StreamCore engine (experimental) listening on " + server.host() + ":" + server.port() + " flushPolicy=" + policy);
        done.await();
    }
}
