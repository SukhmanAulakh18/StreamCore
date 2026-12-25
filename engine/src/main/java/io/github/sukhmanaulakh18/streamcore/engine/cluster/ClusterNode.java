package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import io.github.sukhmanaulakh18.streamcore.engine.broker.Broker;
import io.github.sukhmanaulakh18.streamcore.engine.broker.BrokerConfig;
import io.github.sukhmanaulakh18.streamcore.engine.broker.InvalidPartitionException;
import io.github.sukhmanaulakh18.streamcore.engine.broker.Names;
import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicExistsException;
import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import io.github.sukhmanaulakh18.streamcore.engine.server.ServerConfig;
import io.github.sukhmanaulakh18.streamcore.engine.server.StreamCoreServer;
import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.ratis.RaftConfigKeys;
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.netty.NettyConfigKeys;
import org.apache.ratis.protocol.RaftGroup;
import org.apache.ratis.protocol.RaftGroupId;
import org.apache.ratis.protocol.RaftPeer;
import org.apache.ratis.protocol.RaftPeerId;
import org.apache.ratis.rpc.SupportedRpcType;
import org.apache.ratis.server.DivisionInfo;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.util.TimeDuration;

/**
 * One cluster node: a Ratis peer (controller state machine and, when elected, controller logic), the local
 * {@link Broker} with logs only for the partitions this node replicates, and the client-facing server.
 */
public final class ClusterNode implements ClusterService, Closeable {
    private static final System.Logger LOG = System.getLogger(ClusterNode.class.getName());
    private static final RaftGroupId GROUP_ID =
            RaftGroupId.valueOf(UUID.nameUUIDFromBytes("streamcore-controller".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

    /** Ratis peer id of a node. The test link proxy relies on this exact form. */
    public static String peerId(int node) {
        return "n" + node;
    }

    /** Ratis client id used by node {@code node}; fixed so a test proxy can tell whose request it sees. */
    public static UUID clientUuid(int node) {
        return new UUID(0x5C0DEC11E47L, node * 2L);
    }

    private final ClusterConfig config;
    private final Broker broker;
    private final RaftServer raft;
    private final ControllerClient client;
    private final ControllerLogic logic;
    private final StreamCoreServer server;
    private final ReplicaManager replicas;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile boolean registered;
    private volatile ControllerStateMachine stateMachine;
    private final int maxPartitions;

    private ClusterNode(ClusterConfig config, Broker broker, RaftServer raft, ControllerClient client,
                        ControllerLogic logic, StreamCoreServer server, ReplicaManager replicas, int maxPartitions) {
        this.config = config;
        this.broker = broker;
        this.raft = raft;
        this.client = client;
        this.logic = logic;
        this.server = server;
        this.replicas = replicas;
        this.maxPartitions = maxPartitions;
        this.scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "streamcore-cluster-" + config.nodeId());
            t.setDaemon(true);
            return t;
        });
    }

    public static ClusterNode start(ClusterConfig config, Path dataDir, BrokerConfig brokerConfig,
                                    ServerConfig serverConfig) throws IOException {
        ClusterConfig.Peer self = config.self();
        Broker broker = Broker.open(dataDir, brokerConfig);
        RaftServer raft = null;
        ControllerClient client = null;
        StreamCoreServer server = null;
        ReplicaManager replicas = null;
        try {
            RaftProperties props = raftProperties(config);
            List<RaftPeer> peers = new ArrayList<>();
            for (ClusterConfig.Peer p : config.peers()) {
                peers.add(RaftPeer.newBuilder().setId(RaftPeerId.valueOf(peerId(p.id())))
                        .setAddress(p.host() + ":" + p.raftPort()).build());
            }
            RaftGroup group = RaftGroup.valueOf(GROUP_ID, peers);
            MetadataCache cache = new MetadataCache();
            ControllerStateMachine sm = new ControllerStateMachine(cache);
            client = new ControllerClient(group, props, clientUuid(config.nodeId()));
            ControllerLogic logic = new ControllerLogic(config.nodeId(), config.sessionTimeout(), cache, client, System::nanoTime);
            sm.setHeartbeatSink(logic::onHeartbeat);
            raft = RaftServer.newBuilder()
                    .setServerId(RaftPeerId.valueOf(peerId(config.nodeId())))
                    .setGroup(group)
                    .setProperties(props)
                    .setStateMachine(sm)
                    .setOption(java.nio.file.Files.isDirectory(config.raftStorageDir().resolve(GROUP_ID.getUuid().toString()))
                            ? org.apache.ratis.server.storage.RaftStorage.StartupOption.RECOVER
                            : org.apache.ratis.server.storage.RaftStorage.StartupOption.FORMAT)
                    .build();
            replicas = new ReplicaManager(config, broker, cache, client, dataDir);
            ClusterNode node = new ClusterNode(config, broker, raft, client, logic, null, replicas, brokerConfig.maxPartitionsPerTopic());
            node.attach(cache);
            node.stateMachine = sm;
            raft.start();
            server = StreamCoreServer.start(broker, serverConfig.withHost(self.host()).withPort(self.dataPort()), node);
            node.serverRef(server);
            node.startThreads();
            return node;
        } catch (IOException | RuntimeException e) {
            if (replicas != null) replicas.close(false);
            closeQuietly(server, raft, client, broker);
            throw e;
        }
    }

    private static RaftProperties raftProperties(ClusterConfig config) {
        RaftProperties props = new RaftProperties();
        RaftConfigKeys.Rpc.setType(props, SupportedRpcType.NETTY);
        NettyConfigKeys.Server.setHost(props, config.self().host());
        NettyConfigKeys.Server.setPort(props, config.self().effectiveRaftBindPort());
        RaftServerConfigKeys.setStorageDir(props, List.of(config.raftStorageDir().toFile()));
        long min = Math.max(500, config.sessionTimeout().toMillis() / 3);
        RaftServerConfigKeys.Rpc.setTimeoutMin(props, TimeDuration.valueOf(min, TimeUnit.MILLISECONDS));
        RaftServerConfigKeys.Rpc.setTimeoutMax(props, TimeDuration.valueOf(min * 3 / 2, TimeUnit.MILLISECONDS));
        RaftServerConfigKeys.Snapshot.setAutoTriggerEnabled(props, true);
        RaftServerConfigKeys.Snapshot.setAutoTriggerThreshold(props, config.snapshotThreshold());
        RaftServerConfigKeys.Snapshot.setRetentionFileNum(props, 2);
        return props;
    }

    // Wiring that needs the node instance (constructed after the Raft server it owns).
    private volatile StreamCoreServer serverRef;

    private void serverRef(StreamCoreServer s) {
        this.serverRef = s;
    }

    private void attach(MetadataCache externalCache) {
        // The state machine fills `externalCache`; this node reads it through view().
        externalCache.addListener(this::reconcile);
        this.cacheRef = externalCache;
    }

    private volatile MetadataCache cacheRef;
    private volatile long registrationIndex = -1;
    private boolean replicating; // only touched by the scheduler thread

    private void startThreads() {
        long hb = config.heartbeatInterval().toMillis();
        scheduler.scheduleWithFixedDelay(this::heartbeatOnce, 0, hb, TimeUnit.MILLISECONDS);
        long tick = Math.max(50, Math.min(250, hb / 2));
        scheduler.scheduleWithFixedDelay(this::controllerTick, tick, tick, TimeUnit.MILLISECONDS);
    }

    private void heartbeatOnce() {
        if (closed.get()) return;
        try {
            if (!registered) {
                ControllerClient.Reply reply = client.send(new Command.RegisterNode(config.nodeId()));
                registered = reply.accepted();
                if (registered) registrationIndex = reply.logIndex();
            }
            client.heartbeat(config.nodeId());
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "node " + config.nodeId() + " heartbeat failed: " + e);
        }
    }

    /**
     * Starts replication once this node has applied its own registration, so everything committed before this
     * start. Before that, the replay of the metadata log shows old states: acting on one (this node leading with
     * an ISR of one) would move the high watermark over records that were never replicated.
     */
    private void startReplicationOnceCaughtUp() {
        if (replicating || registrationIndex < 0 || stateMachine.getLastAppliedTermIndex().getIndex() < registrationIndex) return;
        replicating = true;
        replicas.start(); // after attach: the local logs of a new topic exist before replicas hear about it
    }

    private void controllerTick() {
        if (closed.get()) return;
        startReplicationOnceCaughtUp();
        try {
            DivisionInfo info = raft.getDivision(GROUP_ID).getInfo();
            long term = info.isLeader() && info.isLeaderReady() ? info.getCurrentTerm() : -1;
            logic.tick(term);
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "controller tick failed: " + e);
        }
    }

    /** Creates local logs when this node becomes a replica of a topic; idempotent. */
    private void reconcile(TopicPartition tp, int leader, int epoch, List<Integer> isr) {
        if (closed.get()) return;
        ClusterView.TopicInfo t = cacheRef.view().topics().get(tp.topic());
        if (t == null || broker.hasTopic(t.name())) return;
        TreeSet<Integer> mine = new TreeSet<>();
        for (int p = 0; p < t.partitions().size(); p++) {
            if (t.partitions().get(p).replicas().contains(config.nodeId())) mine.add(p);
        }
        if (mine.isEmpty()) return;
        try {
            broker.createTopic(t.name(), t.partitions().size(), mine);
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "could not create local logs for " + t.name() + ": " + e);
        }
    }

    // ---- ClusterService ----

    @Override
    public int nodeId() {
        return config.nodeId();
    }

    @Override
    public ClusterView view() {
        return cacheRef.view();
    }

    /** Log index of the controller snapshot this node restored at startup, or -1. */
    public long restoredSnapshotIndex() {
        return stateMachine.loadedSnapshotIndex();
    }

    @Override
    public ReplicaManager replicas() {
        return replicas;
    }

    public MetadataCache metadata() {
        return cacheRef;
    }

    public ControllerClient controllerClient() {
        return client;
    }

    public Broker broker() {
        return broker;
    }

    public int dataPort() {
        return serverRef.port();
    }

    public ClusterConfig config() {
        return config;
    }

    /** The controller (Raft leader) as this node currently knows it, or -1. */
    public int controllerId() {
        try {
            RaftPeerId id = raft.getDivision(GROUP_ID).getInfo().getLeaderId();
            return id == null ? -1 : Integer.parseInt(id.toString().substring(1));
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    public boolean isController() {
        return controllerId() == config.nodeId();
    }

    @Override
    public void createTopic(String name, int partitions) throws IOException {
        createTopic(name, partitions, Math.min(3, config.peers().size()));
    }

    public void createTopic(String name, int partitions, int replicationFactor) throws IOException {
        Names.validateTopic(name);
        if (partitions < 1 || partitions > maxPartitions) {
            throw new InvalidPartitionException("partitions must be in [1, " + maxPartitions + "] but was " + partitions);
        }
        ControllerClient.Reply r = client.send(new Command.CreateTopic(name, partitions, replicationFactor));
        if (r.accepted()) return;
        if (r.reason().contains("exists")) throw new TopicExistsException("topic already exists: " + name);
        throw new IllegalArgumentException(r.reason());
    }

    // ---- shutdown ----

    /** Graceful: stop serving clients, then Raft, then close the logs. */
    @Override
    public void close() throws IOException {
        stop(true);
    }

    /**
     * Abrupt: no connection draining. Stops Raft and the sockets first, so peers see this node vanish without a
     * leave. In-process, so threads and file descriptors are released but nothing is flushed that a crash
     * would lose beyond what the broker's own close does.
     */
    public void kill() throws IOException {
        stop(false);
    }

    private void stop(boolean graceful) throws IOException {
        if (!closed.compareAndSet(false, true)) return;
        scheduler.shutdownNow();
        StreamCoreServer s = serverRef;
        if (graceful) {
            if (s != null) s.shutdown(Duration.ofSeconds(5));
            replicas.close(true);
            closeQuietly(null, raft, client, broker);
        } else {
            closeQuietly(null, raft, client, null);
            if (s != null) s.shutdown(Duration.ZERO);
            replicas.close(false); // a crash writes no final checkpoint
            closeQuietly(null, null, null, broker);
        }
    }

    private static void closeQuietly(StreamCoreServer server, RaftServer raft, ControllerClient client, Broker broker) {
        if (server != null) server.shutdown(Duration.ZERO);
        try {
            if (raft != null) raft.close();
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "raft close: " + e);
        }
        try {
            if (client != null) client.close();
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "client close: " + e);
        }
        try {
            if (broker != null) broker.close();
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "broker close: " + e);
        }
    }
}
