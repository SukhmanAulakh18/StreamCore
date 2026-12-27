package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreClient;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ErrorCode;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.OffsetForLeaderEpochResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ReplicaFetchRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ReplicaFetchResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;

/**
 * One thread (a platform thread, see {@link ReplicaManager}) that makes this node's log of one partition follow the leader of one epoch.
 *
 * <p>Order of work, as in the ADR: first reconcile (ask the leader where this node's last epoch ends and
 * truncate to it), then fetch in a loop. A fenced answer or an offset or epoch mismatch sends it back to
 * reconcile. The thread is never interrupted (an interrupt would close a log's file channel); {@link #cancel}
 * flips a flag and closes the socket, and the loop exits on its next check.
 */
final class ReplicaFetcher implements Runnable {
    private static final System.Logger LOG = System.getLogger(ReplicaFetcher.class.getName());
    static final int FETCH_MAX_BYTES = 1 << 20;
    private static final Duration IO_TIMEOUT = Duration.ofSeconds(3);
    private static final long IDLE_MILLIS = 20;
    private static final long BACKOFF_MILLIS = 100;
    private static final int MAX_RECONCILE_ROUNDS = 64;

    private final ReplicaManager manager;
    private final PartitionReplica replica;
    private final ClusterConfig.Peer leader;
    private final int epoch;
    private final long generation;
    private volatile boolean cancelled;
    private volatile StreamCoreClient client;

    ReplicaFetcher(ReplicaManager manager, PartitionReplica replica, ClusterConfig.Peer leader, int epoch, long generation) {
        this.manager = manager;
        this.replica = replica;
        this.leader = leader;
        this.epoch = epoch;
        this.generation = generation;
    }

    void cancel() {
        cancelled = true;
        closeClient();
    }

    private void closeClient() {
        StreamCoreClient c = client;
        client = null;
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }

    private StreamCoreClient connected() throws IOException {
        StreamCoreClient c = client;
        if (c == null) throw new IOException("fetcher cancelled");
        return c;
    }

    private boolean active() {
        return !cancelled && !manager.isClosed() && replica.isFollowerGeneration(generation);
    }

    @Override
    public void run() {
        boolean reconcile = true;
        try {
            while (active()) {
                if (manager.fetchPaused()) {
                    pause(IDLE_MILLIS);
                    continue;
                }
                try {
                    if (client == null) client = StreamCoreClient.connect(leader.host(), leader.dataPort(), IO_TIMEOUT);
                    if (reconcile) {
                        reconcile();
                        reconcile = false;
                    } else if (!fetchOnce()) {
                        reconcile = true;
                    }
                } catch (StreamCoreException e) {
                    ErrorCode code = e.code();
                    LOG.log(System.Logger.Level.DEBUG, replica.tp() + ": leader " + leader.id() + " answered " + code);
                    if (code == ErrorCode.OFFSET_OUT_OF_RANGE || code == ErrorCode.FENCED_LEADER_EPOCH) reconcile = true;
                    pause(BACKOFF_MILLIS);
                } catch (IOException e) {
                    if (!cancelled) LOG.log(System.Logger.Level.DEBUG, replica.tp() + ": fetch from " + leader.id() + " failed: " + e);
                    closeClient();
                    pause(BACKOFF_MILLIS);
                }
            }
        } catch (RuntimeException | Error e) {
            if (cancelled || manager.isClosed()) return;
            // Fail-stop for this partition: carrying on could hide a lost invariant (for example a truncate below the HW).
            LOG.log(System.Logger.Level.ERROR, "replica of " + replica.tp() + " stopped: " + e, e);
            replica.markFailed(e + (e.getStackTrace().length == 0 ? "" : " at " + e.getStackTrace()[0]));
        } finally {
            closeClient();
        }
    }

    private void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            cancelled = true; // shutdown; never expected otherwise
            Thread.currentThread().interrupt();
        }
    }

    /**
     * An IO error from our own log is not a network error: retrying could carry on over data that is not durable
     * (as on the leader, see PartitionWriter). Unchecked, so it reaches the fail-stop branch of {@link #run}.
     */
    private static UncheckedIOException localDiskError(IOException e) {
        return new UncheckedIOException("local log write failed: " + e.getMessage(), e);
    }

    /** One fetch round. Returns false if the response did not apply and the log must be reconciled. */
    private boolean fetchOnce() throws IOException {
        long[] pos = replica.followerPosition();
        long leo = pos[0];
        ReplicaFetchResponse resp = connected().replicaFetch(new ReplicaFetchRequest(
                manager.selfId(), replica.tp().topic(), replica.tp().partition(), leo, (int) pos[1], epoch, FETCH_MAX_BYTES));
        try {
            if (!replica.applyFetched(generation, leo, resp)) return !active();
        } catch (IOException e) {
            throw localDiskError(e);
        }
        if (resp.records().isEmpty()) pause(IDLE_MILLIS);
        return true;
    }

    /**
     * KIP-101 style: ask the leader where the epoch of our last record ends, truncate to that (or to our end of
     * log if shorter), and repeat while the leader's answer is for an older epoch than we asked about.
     */
    private void reconcile() throws IOException {
        for (int round = 0; round < MAX_RECONCILE_ROUNDS && active(); round++) {
            long[] pos = replica.followerPosition();
            long leo = pos[0];
            int lastEpoch = (int) pos[1];
            long hw = pos[2];
            if (leo == 0) return;
            long target;
            boolean settled;
            if (lastEpoch < 0) {
                // Records without any epoch information: only what is known to be committed can be trusted.
                target = Math.min(leo, hw);
                settled = true;
            } else {
                OffsetForLeaderEpochResponse r = connected().offsetForLeaderEpoch(
                        replica.tp().topic(), replica.tp().partition(), epoch, lastEpoch);
                if (r.endOffset() < 0) {
                    target = Math.min(leo, hw); // the leader knows nothing that old
                    settled = true;
                } else {
                    target = Math.min(leo, r.endOffset());
                    settled = r.epoch() == lastEpoch;
                }
            }
            if (target < leo) {
                try {
                    replica.truncateFollower(generation, target);
                } catch (IOException e) {
                    throw localDiskError(e);
                }
            }
            if (settled || target >= leo) return;
        }
    }
}
