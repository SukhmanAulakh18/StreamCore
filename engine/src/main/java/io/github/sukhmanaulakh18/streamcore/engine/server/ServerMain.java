package io.github.sukhmanaulakh18.streamcore.engine.server;

import io.github.sukhmanaulakh18.streamcore.engine.broker.Broker;
import io.github.sukhmanaulakh18.streamcore.engine.broker.BrokerConfig;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.ClusterConfig;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.ClusterNode;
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
        Integer nodeId = null;
        String peers = null;
        String raftDir = null;
        Long sessionTimeoutMs = null;
        long retentionBytes = -1;
        Long retentionMs = null;
        Integer maxTotalPartitions = null;
        Long frameTimeoutMs = null;
        Long writeTimeoutMs = null;
        try {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--data-dir" -> dataDir = args[++i];
                    case "--port" -> port = Integer.parseInt(args[++i]);
                    case "--host" -> host = args[++i];
                    case "--node-id" -> nodeId = Integer.parseInt(args[++i]);
                    case "--peers" -> peers = args[++i];
                    case "--raft-dir" -> raftDir = args[++i];
                    case "--session-timeout-ms" -> sessionTimeoutMs = Long.parseLong(args[++i]);
                    case "--retention-bytes" -> retentionBytes = Long.parseLong(args[++i]);
                    case "--retention-ms" -> retentionMs = Long.parseLong(args[++i]);
                    case "--max-total-partitions" -> maxTotalPartitions = Integer.parseInt(args[++i]);
                    case "--frame-timeout-ms" -> frameTimeoutMs = Long.parseLong(args[++i]);
                    case "--write-timeout-ms" -> writeTimeoutMs = Long.parseLong(args[++i]);
                    default -> throw new IllegalArgumentException("unknown argument " + args[i]);
                }
            }
            if (dataDir == null) throw new IllegalArgumentException("--data-dir is required");
            if ((nodeId == null) != (peers == null)) {
                throw new IllegalArgumentException("--node-id and --peers must be given together");
            }
        } catch (RuntimeException e) {
            System.err.println("error: " + (e instanceof ArrayIndexOutOfBoundsException ? "missing value" : e.getMessage()));
            System.err.println("usage: ServerMain --data-dir <path> [--port <n>] [--host <h>]\n"
                    + "       [--retention-bytes <n>] [--retention-ms <n>] [--max-total-partitions <n>]\n"
                    + "       [--frame-timeout-ms <n>] [--write-timeout-ms <n>]\n"
                    + "       cluster mode (experimental): --node-id <n> --peers 0=host:raftPort:dataPort,1=... [--raft-dir <path>] [--session-timeout-ms <n>]");
            System.exit(2);
            return;
        }
        BrokerConfig brokerConfig;
        ServerConfig serverConfig;
        try {
            var logConfig = BrokerConfig.defaults().logConfig().withRetentionBytes(retentionBytes);
            if (retentionMs != null) logConfig = logConfig.withRetentionTime(Duration.ofMillis(retentionMs));
            brokerConfig = BrokerConfig.defaults().withLogConfig(logConfig);
            if (maxTotalPartitions != null) brokerConfig = brokerConfig.withMaxTotalPartitions(maxTotalPartitions);
            serverConfig = ServerConfig.defaults().withHost(host).withPort(port);
            if (frameTimeoutMs != null) serverConfig = serverConfig.withFrameTimeout(Duration.ofMillis(frameTimeoutMs));
            if (writeTimeoutMs != null) serverConfig = serverConfig.withWriteTimeout(Duration.ofMillis(writeTimeoutMs));
        } catch (RuntimeException e) {
            System.err.println("error: " + e.getMessage());
            System.exit(2);
            return;
        }
        if (nodeId != null) {
            ClusterConfig cc;
            try {
                cc = ClusterConfig.of(nodeId, ClusterConfig.parsePeers(peers),
                        Path.of(raftDir != null ? raftDir : dataDir + "/raft"));
                if (sessionTimeoutMs != null) cc = cc.withSessionTimeout(Duration.ofMillis(sessionTimeoutMs));
            } catch (RuntimeException e) {
                System.err.println("error: " + e.getMessage());
                System.exit(2);
                return;
            }
            final ClusterConfig clusterConfig = cc;
            ClusterNode node = ClusterNode.start(cc, Path.of(dataDir), brokerConfig, serverConfig);
            CountDownLatch stopped = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    node.close();
                    System.out.println("StreamCore engine node " + clusterConfig.nodeId() + " stopped cleanly");
                } catch (Exception e) {
                    System.err.println("shutdown failed: " + e);
                } finally {
                    stopped.countDown();
                }
            }, "streamcore-shutdown"));
            System.out.println("StreamCore engine (experimental) node " + cc.nodeId() + " serving clients on "
                    + cc.self().host() + ":" + cc.self().dataPort() + ", raft on port " + cc.self().raftPort());
            stopped.await();
            return;
        }
        Broker broker = Broker.open(Path.of(dataDir), brokerConfig);
        StreamCoreServer server = StreamCoreServer.start(broker, serverConfig);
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
