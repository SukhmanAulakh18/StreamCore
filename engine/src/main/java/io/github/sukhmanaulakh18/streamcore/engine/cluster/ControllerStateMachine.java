package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;
import org.apache.ratis.proto.RaftProtos;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.protocol.RaftGroupId;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.protocol.TermIndex;
import org.apache.ratis.server.storage.RaftStorage;
import org.apache.ratis.statemachine.SnapshotInfo;
import org.apache.ratis.statemachine.StateMachineStorage;
import org.apache.ratis.statemachine.TransactionContext;
import org.apache.ratis.statemachine.impl.BaseStateMachine;
import org.apache.ratis.statemachine.impl.SimpleStateMachineStorage;
import org.apache.ratis.statemachine.impl.SingleFileSnapshotInfo;
import org.apache.ratis.util.MD5FileUtil;

/**
 * The replicated controller state. Commands arrive as Raft log entries and are applied in log order by
 * {@link ClusterView#apply}, which is deterministic. Heartbeats are not log entries: they arrive as Ratis
 * read-only queries, which the leader answers from this class without writing the log (see replication.md).
 *
 * <p>Reply of a command: byte 0 = accepted (1) or rejected (0), then a UTF-8 reason.
 */
public final class ControllerStateMachine extends BaseStateMachine {
    static final byte HEARTBEAT = 'H';

    private final SimpleStateMachineStorage storage = new SimpleStateMachineStorage();
    private final MetadataCache cache;
    private final Object lock = new Object();
    private ClusterView view = ClusterView.EMPTY;
    private volatile long loadedSnapshotIndex = -1;
    private volatile IntConsumer heartbeatSink = n -> {};

    public ControllerStateMachine(MetadataCache cache) {
        this.cache = cache;
    }

    /** Log index of the snapshot this state machine last restored from, or -1 if it never loaded one. */
    long loadedSnapshotIndex() {
        return loadedSnapshotIndex;
    }

    void setHeartbeatSink(IntConsumer sink) {
        this.heartbeatSink = sink;
    }

    @Override
    public void initialize(RaftServer server, RaftGroupId groupId, RaftStorage raftStorage) throws IOException {
        super.initialize(server, groupId, raftStorage);
        storage.init(raftStorage);
        load(storage.loadLatestSnapshot());
    }

    @Override
    public void reinitialize() throws IOException {
        load(storage.loadLatestSnapshot());
    }

    private void load(SingleFileSnapshotInfo snapshot) throws IOException {
        if (snapshot == null) return;
        byte[] bytes = Files.readAllBytes(snapshot.getFile().getPath());
        ClusterView loaded = ClusterView.fromSnapshot(bytes);
        loadedSnapshotIndex = snapshot.getIndex();
        synchronized (lock) {
            view = loaded;
            setLastAppliedTermIndex(snapshot.getTermIndex());
        }
        cache.update(loaded);
    }

    @Override
    public StateMachineStorage getStateMachineStorage() {
        return storage;
    }

    @Override
    public SnapshotInfo getLatestSnapshot() {
        return storage.getLatestSnapshot();
    }

    @Override
    public long takeSnapshot() throws IOException {
        TermIndex last;
        byte[] bytes;
        synchronized (lock) {
            last = getLastAppliedTermIndex();
            bytes = view.toSnapshot();
        }
        if (last == null || last.getIndex() < 0) return INVALID_INDEX;
        File target = storage.getSnapshotFile(last.getTerm(), last.getIndex());
        File tmp = new File(target.getPath() + ".tmp");
        Files.write(tmp.toPath(), bytes);
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        MD5FileUtil.computeAndSaveMd5ForFile(target);
        storage.loadLatestSnapshot();
        return last.getIndex();
    }

    private static final long INVALID_INDEX = -1;

    @Override
    public CompletableFuture<Message> applyTransaction(TransactionContext trx) {
        RaftProtos.LogEntryProto entry = trx.getLogEntry();
        byte[] data = entry.getStateMachineLogEntry().getLogData().toByteArray();
        ClusterView.Applied result;
        synchronized (lock) {
            try {
                result = view.apply(Command.decode(data));
            } catch (IOException | RuntimeException e) {
                result = new ClusterView.Applied(view, false, "undecodable command: " + e.getMessage());
            }
            view = result.view();
            updateLastAppliedTermIndex(entry.getTerm(), entry.getIndex());
        }
        cache.update(result.view());
        byte[] reason = result.reason().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ByteBuffer reply = ByteBuffer.allocate(1 + reason.length);
        reply.put((byte) (result.accepted() ? 1 : 0)).put(reason).flip();
        return CompletableFuture.completedFuture(Message.valueOf(org.apache.ratis.thirdparty.com.google.protobuf.ByteString.copyFrom(reply)));
    }

    /** Only the Raft leader runs queries, so a heartbeat reaching here is by definition addressed to the controller. */
    @Override
    public CompletableFuture<Message> query(Message request) {
        byte[] b = request.getContent().toByteArray();
        if (b.length == 5 && b[0] == HEARTBEAT) {
            heartbeatSink.accept(ByteBuffer.wrap(b, 1, 4).getInt());
            return CompletableFuture.completedFuture(Message.valueOf("ok"));
        }
        return CompletableFuture.failedFuture(new IllegalArgumentException("unknown query"));
    }

    static Message heartbeat(int node) {
        return Message.valueOf(org.apache.ratis.thirdparty.com.google.protobuf.ByteString.copyFrom(
                ByteBuffer.allocate(5).put(HEARTBEAT).putInt(node).flip()));
    }
}
