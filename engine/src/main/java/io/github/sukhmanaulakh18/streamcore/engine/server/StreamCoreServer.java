package io.github.sukhmanaulakh18.streamcore.engine.server;

import io.github.sukhmanaulakh18.streamcore.engine.broker.Broker;
import io.github.sukhmanaulakh18.streamcore.engine.broker.ProduceResult;
import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.ClusterView;
import io.github.sukhmanaulakh18.streamcore.engine.broker.Partitioner;
import io.github.sukhmanaulakh18.streamcore.engine.broker.UnknownTopicException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.PartitionMetadata;
import io.github.sukhmanaulakh18.streamcore.engine.replication.LeaderNotAvailableException;
import io.github.sukhmanaulakh18.streamcore.engine.replication.NotLeaderException;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.Codec;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.CommitOffsetRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.CommitOffsetResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.CreateTopicRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.CreateTopicResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.DecodedRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ErrorCode;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchOffsetRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchOffsetResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.OffsetForLeaderEpochRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ReplicaFetchRequest;
import io.github.sukhmanaulakh18.streamcore.engine.replication.FencedLeaderEpochException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchedRecord;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FrameIO;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FrameTooLargeException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.HealthRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.HealthResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.MalformedFrameException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.MetadataRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.MetadataResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRecord;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.Response;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.TopicMetadata;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.UnknownApiException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.UnsupportedVersionException;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * TCP server for wire protocol v1 (see docs/engine/protocol.md). One platform acceptor thread; each
 * connection runs on its own virtual thread with blocking I/O and handles its requests strictly one at a
 * time, in order.
 *
 * <p><strong>Security:</strong> no authentication and no TLS. Bind to loopback only (the default).
 *
 * <p>Shutdown order: {@link #shutdown(Duration)} (or {@link #close()}) stops the server, and only afterwards
 * the owner closes the {@link Broker}, which drains the write queues. The server never closes the broker.
 */
public final class StreamCoreServer implements Closeable {
    private static final System.Logger LOG = System.getLogger(StreamCoreServer.class.getName());
    private static final Duration CLOSE_DEADLINE = Duration.ofSeconds(10);

    private final Broker broker;
    private final ClusterService cluster; // null in single-node mode
    private final Partitioner partitioner = new Partitioner();
    private final ServerConfig config;
    private final ServerSocket serverSocket;
    private final Semaphore permits;
    private final Set<Conn> conns = ConcurrentHashMap.newKeySet();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong connSeq = new AtomicLong();
    private final Thread acceptor;
    private final Thread watchdog;
    private final AcceptFn acceptFn;
    private volatile boolean draining;

    /** Test seam for the accept call. */
    @FunctionalInterface
    interface AcceptFn {
        Socket accept(ServerSocket ss) throws IOException;
    }

    /** How long the acceptor sleeps after a failed accept (for example EMFILE) instead of spinning. */
    static final long ACCEPT_BACKOFF_MILLIS = 100;

    private StreamCoreServer(
            Broker broker, ClusterService cluster, ServerConfig config, ServerSocket serverSocket, AcceptFn acceptFn) {
        this.acceptFn = acceptFn;
        this.broker = broker;
        this.cluster = cluster;
        this.config = config;
        this.serverSocket = serverSocket;
        this.permits = new Semaphore(config.maxConnections());
        this.acceptor = new Thread(this::acceptLoop, "streamcore-acceptor");
        this.watchdog = Thread.ofPlatform().daemon().name("streamcore-write-watchdog").unstarted(this::watchdogLoop);
    }

    public static StreamCoreServer start(Broker broker, ServerConfig config) throws IOException {
        return start(broker, config, null);
    }

    /**
     * Cluster mode when {@code cluster} is non-null: topics are created through the controller, metadata comes
     * from the node's metadata cache, and produce/fetch are served only by the partition's leader.
     */
    public static StreamCoreServer start(Broker broker, ServerConfig config, ClusterService cluster) throws IOException {
        return start(broker, config, cluster, ServerSocket::accept);
    }

    static StreamCoreServer start(Broker broker, ServerConfig config, ClusterService cluster, AcceptFn acceptFn)
            throws IOException {
        ServerSocket ss = new ServerSocket();
        try {
            ss.setReuseAddress(true);
            ss.bind(new java.net.InetSocketAddress(InetAddress.getByName(config.host()), config.port()), 128);
        } catch (IOException | RuntimeException e) {
            ss.close();
            throw e;
        }
        StreamCoreServer s = new StreamCoreServer(broker, cluster, config, ss, acceptFn);
        s.acceptor.start();
        s.watchdog.start();
        return s;
    }

    public int port() {
        return serverSocket.getLocalPort();
    }

    public String host() {
        return config.host();
    }

    public long rejectedConnections() {
        return rejected.get();
    }

    public int activeConnections() {
        return conns.size();
    }

    // ---- accepting ----

    private void acceptLoop() {
        while (!draining) {
            Socket s;
            try {
                s = acceptFn.accept(serverSocket);
            } catch (IOException e) {
                if (draining || serverSocket.isClosed()) return;
                LOG.log(System.Logger.Level.WARNING, "accept failed: " + e);
                // Typically EMFILE: retrying at once would spin a core while the condition lasts.
                try {
                    Thread.sleep(ACCEPT_BACKOFF_MILLIS);
                } catch (InterruptedException ie) {
                    return;
                }
                continue;
            }
            if (!permits.tryAcquire()) {
                rejected.incrementAndGet();
                closeQuietly(s);
                continue;
            }
            Conn c = null;
            try {
                s.setSoTimeout((int) config.idleTimeout().toMillis());
                s.setTcpNoDelay(true);
                c = new Conn(s);
                conns.add(c);
                Thread.ofVirtual().name("streamcore-conn-", connSeq.incrementAndGet()).start(c);
            } catch (IOException | RuntimeException e) {
                if (c != null) conns.remove(c);
                permits.release();
                closeQuietly(s);
            }
        }
    }

    /**
     * Blocking socket writes have no timeout, so a client that stops reading would pin a connection (and, once the
     * kernel buffers fill, its virtual thread) forever. Each write records its start time; this thread closes any
     * connection whose write has run longer than {@code writeTimeout}, which makes the blocked write fail.
     */
    private void watchdogLoop() {
        long limit = config.writeTimeout().toNanos();
        long sweepMillis = Math.max(10, Math.min(1000, config.writeTimeout().toMillis() / 4));
        while (!draining) {
            try {
                Thread.sleep(sweepMillis);
            } catch (InterruptedException e) {
                return;
            }
            long now = System.nanoTime();
            for (Conn c : conns) {
                if (c.writing && now - c.writeStartNanos > limit) {
                    LOG.log(System.Logger.Level.WARNING, "closing connection: write did not complete in " + config.writeTimeout());
                    closeQuietly(c.socket);
                }
            }
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }

    // ---- shutdown ----

    /**
     * Graceful shutdown; idempotent. Stops accepting, lets each connection finish the request it is handling,
     * answers further requests with SHUTTING_DOWN, then force-closes whatever remains after {@code deadline}.
     * Does not close the broker: close it afterwards so the write queues drain.
     */
    public synchronized void shutdown(Duration deadline) {
        draining = true;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
            // nothing to do
        }
        try {
            acceptor.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        long end = System.nanoTime() + deadline.toNanos();
        while (!conns.isEmpty() && System.nanoTime() < end) {
            for (Conn c : conns) c.wakeIfIdle();
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        for (Conn c : conns) closeQuietly(c.socket);
        long grace = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!conns.isEmpty() && System.nanoTime() < grace) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    @Override
    public void close() {
        shutdown(CLOSE_DEADLINE);
    }

    // ---- connections ----

    private final class Conn implements Runnable {
        final Socket socket;
        volatile boolean busy;
        volatile boolean writing;
        volatile long writeStartNanos;

        Conn(Socket socket) {
            this.socket = socket;
        }

        void wakeIfIdle() {
            if (!busy) {
                try {
                    socket.shutdownInput();
                } catch (IOException ignored) {
                    // already closed
                }
            }
        }

        @Override
        public void run() {
            try (socket) {
                DeadlineInputStream raw = new DeadlineInputStream(
                        socket, (int) config.idleTimeout().toMillis(), config.frameTimeout().toNanos());
                InputStream in = new BufferedInputStream(raw);
                OutputStream out = new BufferedOutputStream(socket.getOutputStream());
                serve(raw, in, out);
            } catch (IOException e) {
                // peer went away or timed out; nothing to report
            } finally {
                conns.remove(this);
                permits.release();
            }
        }

        private void serve(DeadlineInputStream raw, InputStream in, OutputStream out) throws IOException {
            while (true) {
                raw.awaitFrame();
                if (in.available() > 0) raw.arm(); // part of the next frame is already buffered
                ByteBuffer frame;
                try {
                    frame = FrameIO.readFrame(in, config.maxFrameBytes());
                } catch (SocketTimeoutException e) {
                    return; // idle
                } catch (FrameTooLargeException e) {
                    send(out, Codec.encodeError(-1, ErrorCode.FRAME_TOO_LARGE, e.getMessage()));
                    return;
                } catch (MalformedFrameException e) {
                    send(out, Codec.encodeError(-1, ErrorCode.INVALID_REQUEST, e.getMessage()));
                    return;
                }
                if (frame == null) return;
                busy = true;
                try {
                    if (!handleFrame(frame, out)) return;
                } finally {
                    busy = false;
                }
            }
        }

        /** Returns false if the connection must close. */
        private boolean handleFrame(ByteBuffer frame, OutputStream out) throws IOException {
            if (draining) {
                send(out, Codec.encodeError(peekCorrelationId(frame), ErrorCode.SHUTTING_DOWN, "server is shutting down"));
                return false;
            }
            DecodedRequest req;
            try {
                req = Codec.decodeRequest(frame);
            } catch (UnknownApiException e) {
                send(out, error(e.correlationId(), e));
                return true;
            } catch (UnsupportedVersionException e) {
                send(out, error(e.correlationId(), e));
                return true;
            } catch (MalformedFrameException e) {
                send(out, error(e.correlationId(), e));
                return true;
            } catch (RuntimeException e) {
                send(out, error(peekCorrelationId(frame), e));
                return true;
            }
            int corr = req.header().correlationId();
            ByteBuffer reply;
            try {
                reply = Codec.encodeResponse(corr, dispatch(req));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception e) {
                reply = error(corr, e);
            }
            send(out, reply);
            return true;
        }

        private ByteBuffer error(int corr, Throwable t) {
            ErrorCode code = ErrorMapper.map(t);
            if (code == ErrorCode.UNKNOWN_SERVER_ERROR) {
                LOG.log(System.Logger.Level.ERROR, "internal error handling request", t);
            }
            return Codec.encodeError(corr, code, ErrorMapper.clientMessage(t, code));
        }

        private void send(OutputStream out, ByteBuffer frame) throws IOException {
            writeStartNanos = System.nanoTime();
            writing = true;
            try {
                FrameIO.writeFrame(out, frame);
            } finally {
                writing = false;
            }
        }
    }

    private static int peekCorrelationId(ByteBuffer frame) {
        return frame.limit() >= 8 ? frame.getInt(4) : -1;
    }

    // ---- request handling ----

    private Response dispatch(DecodedRequest d) throws Exception {
        return switch (d.request()) {
            case HealthRequest h -> new HealthResponse((byte) 1);
            case MetadataRequest m -> metadata(m);
            case CreateTopicRequest c -> {
                if (cluster != null) cluster.createTopic(c.topic(), c.partitions());
                else broker.createTopic(c.topic(), c.partitions());
                yield new CreateTopicResponse();
            }
            case ProduceRequest p -> produce(p);
            case FetchRequest f -> fetch(f);
            case CommitOffsetRequest c -> {
                try {
                    broker.commitOffsets(c.group(), Map.of(new TopicPartition(c.topic(), c.partition()), c.offset()));
                } catch (IllegalArgumentException e) {
                    if (ErrorMapper.map(e) == ErrorCode.INVALID_REQUEST) {
                        throw new InvalidOffset(e.getMessage());
                    }
                    throw e;
                }
                yield new CommitOffsetResponse();
            }
            case ReplicaFetchRequest r -> replicaFetch(r);
            case OffsetForLeaderEpochRequest o -> offsetForLeaderEpoch(o);
            case FetchOffsetRequest f -> {
                TopicPartition tp = new TopicPartition(f.topic(), f.partition());
                long lag = broker.lag(f.group(), tp);
                long committed = broker.committedOffset(f.group(), tp).orElse(-1);
                yield new FetchOffsetResponse(committed, lag);
            }
        };
    }

    private Response clusterMetadata(MetadataRequest m) {
        ClusterView view = cluster.view();
        List<String> names = m.topics().isEmpty() ? new ArrayList<>(view.topics().keySet()) : m.topics();
        List<TopicMetadata> out = new ArrayList<>(names.size());
        for (String n : names) {
            ClusterView.TopicInfo t = view.topics().get(n);
            if (t == null) {
                out.add(new TopicMetadata(n, ErrorCode.UNKNOWN_TOPIC.code(), 0, List.of()));
                continue;
            }
            List<PartitionMetadata> parts = new ArrayList<>(t.partitions().size());
            boolean leaderless = false;
            for (int p = 0; p < t.partitions().size(); p++) {
                ClusterView.PartitionInfo info = t.partitions().get(p);
                leaderless |= info.leader() < 0;
                parts.add(new PartitionMetadata(p, info.leader(), info.leaderEpoch()));
            }
            // The wire has no per-partition error; a topic with a leaderless partition reports it for the topic.
            short code = leaderless ? ErrorCode.LEADER_NOT_AVAILABLE.code() : ErrorCode.NONE.code();
            out.add(new TopicMetadata(n, code, parts.size(), List.copyOf(parts)));
        }
        return new MetadataResponse(List.copyOf(out));
    }

    /**
     * Cluster mode: this node must lead the partition ({@code NOT_LEADER} otherwise, {@code LEADER_NOT_AVAILABLE}
     * if none does) and a known request epoch ({@code >= 0}) must equal the current one.
     */
    private int checkLeader(String topic, int partition, int requestEpoch) {
        ClusterView.TopicInfo t = cluster.view().topics().get(topic);
        if (t == null) throw new UnknownTopicException("unknown topic: " + topic);
        if (partition < 0 || partition >= t.partitions().size()) {
            throw new io.github.sukhmanaulakh18.streamcore.engine.broker.InvalidPartitionException(
                    "partition " + partition + " out of range [0, " + t.partitions().size() + ") for topic " + topic);
        }
        ClusterView.PartitionInfo info = t.partitions().get(partition);
        if (info.leader() < 0) throw new LeaderNotAvailableException("no leader for " + topic + "-" + partition);
        if (info.leader() != cluster.nodeId()) {
            throw new NotLeaderException("node " + cluster.nodeId() + " is not the leader of " + topic + "-" + partition
                    + " (leader " + info.leader() + ")");
        }
        if (requestEpoch >= 0 && requestEpoch != info.leaderEpoch()) {
            throw new FencedLeaderEpochException("leader epoch " + requestEpoch + " != current " + info.leaderEpoch());
        }
        return info.leaderEpoch();
    }

    private Response replicaFetch(ReplicaFetchRequest r) throws IOException {
        if (cluster == null) throw new IllegalArgumentException("replication is not enabled on this broker");
        int epoch = checkLeader(r.topic(), r.partition(), r.leaderEpoch());
        int max = Math.min(Math.max(1, r.maxBytes()), config.maxFetchBytes());
        return cluster.replicas().replicaFetch(r, epoch, max);
    }

    private Response offsetForLeaderEpoch(OffsetForLeaderEpochRequest o) {
        if (cluster == null) throw new IllegalArgumentException("replication is not enabled on this broker");
        int epoch = checkLeader(o.topic(), o.partition(), o.leaderEpoch());
        return cluster.replicas().offsetForLeaderEpoch(o, epoch);
    }

    /** Partition -1 in cluster mode: a partition this node leads, by key hash or round robin. */
    private int chooseLedPartition(String topic, byte[] key) {
        ClusterView.TopicInfo t = cluster.view().topics().get(topic);
        if (t == null) throw new UnknownTopicException("unknown topic: " + topic);
        List<Integer> led = new ArrayList<>();
        for (int p = 0; p < t.partitions().size(); p++) {
            if (t.partitions().get(p).leader() == cluster.nodeId()) led.add(p);
        }
        if (led.isEmpty()) throw new NotLeaderException("node " + cluster.nodeId() + " leads no partition of " + topic);
        int i = key != null ? Partitioner.forKey(key, led.size()) : partitioner.nextRoundRobin(led.size());
        return led.get(i);
    }

    private Response metadata(MetadataRequest m) {
        if (cluster != null) return clusterMetadata(m);
        List<String> names = m.topics().isEmpty() ? new ArrayList<>(broker.topics()) : m.topics();
        List<TopicMetadata> out = new ArrayList<>(names.size());
        for (String n : names) {
            try {
                out.add(new TopicMetadata(n, ErrorCode.NONE.code(), broker.partitionCount(n)));
            } catch (io.github.sukhmanaulakh18.streamcore.engine.broker.UnknownTopicException e) {
                out.add(new TopicMetadata(n, ErrorCode.UNKNOWN_TOPIC.code(), 0));
            }
        }
        return new MetadataResponse(List.copyOf(out));
    }

    /** Single-node mode: the leader epoch is always 0, so a client claiming a newer one is fenced. */
    private static void checkEpoch(int leaderEpoch) {
        if (leaderEpoch > 0) {
            throw new FencedLeaderEpochException("leader epoch " + leaderEpoch + " is newer than this broker's epoch 0");
        }
    }

    private Response produce(ProduceRequest p) throws Exception {
        int partition = p.partition();
        boolean acksAll = false;
        int viewEpoch = -1;
        if (cluster != null) {
            if (partition == -1) partition = chooseLedPartition(p.topic(), p.records().get(0).key());
            viewEpoch = checkLeader(p.topic(), partition, p.leaderEpoch());
            acksAll = p.acks() == ProduceRequest.ACKS_ALL;
            // Started leader, and for acks=all an ISR of at least min.insync, before anything is appended.
            cluster.replicas().checkProduce(new TopicPartition(p.topic(), partition), viewEpoch, acksAll);
        } else {
            checkEpoch(p.leaderEpoch());
        }
        if (cluster == null && partition == -1) {
            ProduceRecord r = p.records().get(0);
            // Blocking get on the connection's virtual thread; never attach blocking callbacks to the future.
            ProduceResult res = broker.produceAsync(p.topic(), -1, r.key(), r.value())
                    .get(config.requestTimeout().toNanos(), TimeUnit.NANOSECONDS);
            return new ProduceResponse(res.partition(), res.offset());
        }
        long deadline = System.nanoTime() + config.requestTimeout().toNanos();
        List<Log.Entry> entries = new ArrayList<>(p.records().size());
        for (ProduceRecord r : p.records()) entries.add(new Log.Entry(r.timestamp(), r.key(), r.value()));
        long base = broker.produceBatch(p.topic(), partition, entries, config.requestTimeout());
        if (acksAll) {
            // Acknowledge only once the high watermark passed the last record of this request.
            TopicPartition tp = new TopicPartition(p.topic(), partition);
            CompletableFuture<Void> hw = cluster.replicas().awaitHighWatermark(tp, base + entries.size());
            try {
                hw.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                cluster.replicas().abandon(tp, hw);
                throw e;
            }
        }
        return new ProduceResponse(partition, base);
    }

    private Response fetch(FetchRequest f) throws IOException {
        TopicPartition tp = new TopicPartition(f.topic(), f.partition());
        long limit = Long.MAX_VALUE; // exclusive upper bound of what a consumer may see
        if (cluster != null) {
            int epoch = checkLeader(f.topic(), f.partition(), f.leaderEpoch());
            cluster.replicas().requireLeader(tp, epoch);
            limit = cluster.replicas().highWatermark(tp);
        } else {
            checkEpoch(f.leaderEpoch());
        }
        int max = Math.min(f.maxBytes(), config.maxFetchBytes());
        List<FetchedRecord> out = new ArrayList<>();
        if (f.offset() < limit) {
            for (Record r : broker.fetch(f.topic(), f.partition(), f.offset(), max)) {
                if (r.offset() >= limit) break; // never expose records above the high watermark
                out.add(new FetchedRecord(r.offset(), r.timestamp(), r.key(), r.value()));
            }
        } else {
            broker.fetch(f.topic(), f.partition(), f.offset(), 1); // validates the offset; throws if out of range
        }
        long end = cluster != null ? limit : broker.endOffset(tp);
        return new FetchResponse(broker.startOffset(tp), end, List.copyOf(out));
    }

    /** Marker so commit validation failures map to INVALID_OFFSET. */
    static final class InvalidOffset extends RuntimeException {
        private static final long serialVersionUID = 1L;

        InvalidOffset(String m) {
            super(m);
        }
    }
}
