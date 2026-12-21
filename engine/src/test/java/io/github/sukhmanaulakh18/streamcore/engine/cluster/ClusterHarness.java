package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import io.github.sukhmanaulakh18.streamcore.engine.broker.BrokerConfig;
import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import io.github.sukhmanaulakh18.streamcore.engine.server.ServerConfig;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * In-process cluster of N nodes on loopback with ephemeral ports and temp dirs.
 *
 * <p>Fidelity: {@link #kill} stops the node's Ratis server, sockets and broker without a graceful leave or
 * connection draining, but inside one JVM, so it is not a process crash (no lost page cache, no half-written
 * fsync). Every node's Raft port is fronted by a {@link LinkProxy}, so {@link #links()} can partition any
 * pair of nodes. Client (data) ports are direct.
 */
final class ClusterHarness implements AutoCloseable {
    private final Path root;
    private final int n;
    private final Duration sessionTimeout;
    private final Duration heartbeat;
    private final int snapshotThreshold;
    private final Duration replicaLag;
    private final LinkFilter filter = new LinkFilter();
    private final List<LinkProxy> proxies = new ArrayList<>();
    private final List<ClusterConfig.Peer> peers = new ArrayList<>();
    private final Map<Integer, ClusterNode> nodes = new TreeMap<>();

    ClusterHarness(Path root, int n, Duration sessionTimeout, int snapshotThreshold) throws IOException {
        this(root, n, sessionTimeout, snapshotThreshold, Duration.ofSeconds(10));
    }

    ClusterHarness(Path root, int n, Duration sessionTimeout, int snapshotThreshold, Duration replicaLag)
            throws IOException {
        this.replicaLag = replicaLag;
        this.root = root;
        this.n = n;
        this.sessionTimeout = sessionTimeout;
        this.heartbeat = sessionTimeout.dividedBy(5);
        this.snapshotThreshold = snapshotThreshold;
        for (int i = 0; i < n; i++) {
            int realRaft = freePort();
            LinkProxy proxy = new LinkProxy(i, realRaft, filter);
            proxies.add(proxy);
            peers.add(new ClusterConfig.Peer(i, "127.0.0.1", proxy.port(), freePort(), realRaft));
        }
        for (int i = 0; i < n; i++) start(i);
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            s.setReuseAddress(true);
            return s.getLocalPort();
        }
    }

    LinkFilter links() {
        return filter;
    }

    ClusterConfig configOf(int id) {
        return new ClusterConfig(id, peers, root.resolve("raft-" + id), sessionTimeout, heartbeat,
                replicaLag, 2, snapshotThreshold);
    }

    /**
     * Data-path fault: while paused, node {@code id} sends no replica fetches, so it is a slow or cut-off follower
     * of every partition it follows (leader-side serving is unchanged). The data ports are not proxied.
     */
    void pauseFetch(int id, boolean paused) {
        node(id).replicas().setFetchPaused(paused);
    }

    /** Stops every running leader from changing ISRs by itself, so a test can drive ChangeIsr by hand. */
    void pauseIsrMaintenance() {
        for (ClusterNode n : running()) n.replicas().setIsrMaintenancePaused(true);
    }

    Path raftDir(int id) {
        return root.resolve("raft-" + id);
    }

    int dataPort(int id) {
        return peers.get(id).dataPort();
    }

    /**
     * Starts node {@code id}. Ports are picked by binding port 0 and releasing it, so another process can take
     * one in between; on a bind failure the node gets fresh ports (the proxy follows) and starts again.
     */
    synchronized void start(int id) throws IOException {
        if (nodes.containsKey(id)) throw new IllegalStateException("node " + id + " is running");
        Files.createDirectories(root.resolve("data-" + id));
        for (int attempt = 1; ; attempt++) {
            try {
                nodes.put(id, ClusterNode.start(configOf(id), root.resolve("data-" + id), BrokerConfig.defaults(),
                        ServerConfig.defaults()));
                return;
            } catch (IOException | RuntimeException e) {
                if (attempt >= 4 || !isBindFailure(e)) throw e;
                ClusterConfig.Peer old = peers.get(id);
                int realRaft = freePort();
                proxies.get(id).retarget(realRaft);
                peers.set(id, new ClusterConfig.Peer(id, old.host(), old.raftPort(), freePort(), realRaft));
            }
        }
    }

    private static boolean isBindFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.BindException) return true;
            String m = t.getMessage();
            if (m != null && (m.contains("Failed to start NettyRpcService") || m.contains("Address already in use"))) return true;
        }
        return false;
    }

    synchronized ClusterNode node(int id) {
        ClusterNode node = nodes.get(id);
        if (node == null) throw new IllegalStateException("node " + id + " is not running");
        return node;
    }

    synchronized List<ClusterNode> running() {
        return new ArrayList<>(nodes.values());
    }

    synchronized void kill(int id) throws IOException {
        ClusterNode node = nodes.remove(id);
        if (node != null) node.kill();
    }

    void restart(int id) throws IOException {
        kill(id);
        start(id);
    }

    /** The controller as seen by any running node that knows one, or -1. */
    int controllerId() {
        for (ClusterNode node : running()) {
            int c = node.controllerId();
            if (c >= 0 && isRunning(c)) return c;
        }
        return -1;
    }

    synchronized boolean isRunning(int id) {
        return nodes.containsKey(id);
    }

    /** Waits until {@code cond} holds; fails with {@code what} after the timeout. */
    static void await(String what, Duration timeout, Supplier<Boolean> cond) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (cond.get()) return;
            } catch (RuntimeException ignored) {
                // not ready yet
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted waiting for " + what);
            }
        }
        throw new AssertionError("timed out waiting for " + what);
    }

    void awaitController(Duration timeout) {
        await("a controller", timeout, () -> controllerId() >= 0);
    }

    /** All running nodes registered with the controller (so topics can use them). */
    void awaitRegistered(int count, Duration timeout) {
        await(count + " registered nodes", timeout, () -> {
            int c = controllerId();
            return c >= 0 && node(c).view().nodes().size() >= count;
        });
    }

    /** The controller's view of {@code tp} once {@code cond} holds. */
    ClusterView.PartitionInfo awaitPartition(TopicPartition tp, Duration timeout, Predicate<ClusterView.PartitionInfo> cond) {
        ClusterView.PartitionInfo[] out = new ClusterView.PartitionInfo[1];
        await("partition " + tp, timeout, () -> {
            int c = controllerId();
            if (c < 0) return false;
            ClusterView.PartitionInfo p = node(c).view().partition(tp.topic(), tp.partition());
            if (p != null && cond.test(p)) {
                out[0] = p;
                return true;
            }
            return false;
        });
        return out[0];
    }

    /** Waits for a partition with a leader and returns its info. */
    ClusterView.PartitionInfo awaitLeader(TopicPartition tp, Duration timeout) {
        return awaitPartition(tp, timeout, p -> p.leader() >= 0 && isRunning(p.leader()));
    }

    @Override
    public synchronized void close() {
        for (ClusterNode node : new ArrayList<>(nodes.values())) {
            try {
                node.kill();
            } catch (IOException | RuntimeException ignored) {
                // best effort
            }
        }
        nodes.clear();
        for (LinkProxy p : proxies) p.close();
    }
}
