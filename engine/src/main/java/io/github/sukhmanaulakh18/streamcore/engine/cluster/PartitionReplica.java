package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.EpochBoundary;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchedRecord;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ReplicaFetchRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ReplicaFetchResponse;
import io.github.sukhmanaulakh18.streamcore.engine.replication.FencedLeaderEpochException;
import io.github.sukhmanaulakh18.streamcore.engine.replication.LeaderEpochCache;
import io.github.sukhmanaulakh18.streamcore.engine.replication.LeaderNotAvailableException;
import io.github.sukhmanaulakh18.streamcore.engine.replication.NotEnoughReplicasException;
import io.github.sukhmanaulakh18.streamcore.engine.replication.NotLeaderException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Replication state of one partition on this node: its role, leader epoch, ISR, high watermark and, on a
 * leader, what each follower has fetched. All state changes happen under this object's monitor; log I/O for
 * follower appends and truncation also runs under it, so a role change can never interleave with an apply.
 *
 * <p>Invariants: {@code hw <= log end offset}; on a leader {@code hw} never decreases; a follower never
 * truncates below {@code hw}; the leader's ISR always contains the leader.
 */
final class PartitionReplica {
    enum Role { NONE, LEADER, FOLLOWER }

    /** What the leader knows about one follower. */
    private static final class Progress {
        long leo = -1;
        long lastFetchNanos;
        long lastCaughtUpNanos;
        long leaderLeoAtLastFetch = -1;
    }

    private record Waiter(long endOffset, CompletableFuture<Void> future) {}

    /** The ISR change a leader wants committed. */
    record IsrProposal(List<Integer> isr, int epoch) {}

    private final TopicPartition tp;
    private final int self;
    private final int minIsr;
    private final Log log;
    private final LeaderEpochCache epochs;

    private Role role = Role.NONE;
    private int epoch = -1;
    private int leaderId = -1;
    private List<Integer> isr = List.of();
    private List<Integer> replicas = List.of();
    private final Map<Integer, Progress> progress = new HashMap<>();
    private final List<Waiter> waiters = new ArrayList<>();
    private long generation;
    private boolean isrChangeInFlight;
    /**
     * Members of ISR changes this leader proposed and does not know the outcome of. The controller may have
     * committed them, which makes them electable, so the high watermark waits for them too.
     */
    private final Set<Integer> maybeInIsr = new HashSet<>();
    private volatile long hw;
    private volatile boolean failed;
    private volatile String failureReason;

    PartitionReplica(TopicPartition tp, int self, int minIsr, Log log, LeaderEpochCache epochs, long checkpointedHw)
            throws IOException {
        this.tp = tp;
        this.self = self;
        this.minIsr = minIsr;
        this.log = log;
        this.epochs = epochs;
        // After a crash the log may be shorter than the checkpoint says; epochs for records that are gone go too.
        this.hw = Math.max(log.startOffset(), Math.min(checkpointedHw, log.endOffset()));
        epochs.truncateFromEnd(log.endOffset());
    }

    TopicPartition tp() {
        return tp;
    }

    Log log() {
        return log;
    }

    LeaderEpochCache epochs() {
        return epochs;
    }

    long highWatermark() {
        return hw;
    }

    boolean failed() {
        return failed;
    }

    /** What stopped this replica (exception class, message, throw site), or null if it is not stopped. */
    String failureReason() {
        return failed ? failureReason : null;
    }

    synchronized Role role() {
        return role;
    }

    synchronized int epoch() {
        return epoch;
    }

    synchronized List<Integer> isr() {
        return isr;
    }

    synchronized boolean isFollowerGeneration(long gen) {
        return role == Role.FOLLOWER && generation == gen && !failed;
    }

    // ---- role changes ----

    /** Makes this node the leader of {@code newEpoch}. Returns false if it already is, or the epoch is older. */
    synchronized boolean becomeLeader(int newEpoch, List<Integer> newIsr, List<Integer> allReplicas, long nowNanos)
            throws IOException {
        replicas = allReplicas;
        if (role == Role.LEADER && epoch == newEpoch) {
            isr = newIsr;
            recompute();
            return false;
        }
        if (newEpoch < epoch) return false;
        // A leader starts a new epoch at its current end of log. Persist that before accepting any write.
        epochs.assign(newEpoch, log.endOffset());
        failWaiters(new NotLeaderException("leadership of " + tp + " changed"));
        generation++;
        role = Role.LEADER;
        epoch = newEpoch;
        leaderId = self;
        isr = newIsr;
        isrChangeInFlight = false;
        maybeInIsr.clear();
        failed = false;
        progress.clear();
        for (int r : allReplicas) {
            if (r == self) continue;
            Progress p = new Progress();
            p.lastCaughtUpNanos = nowNanos; // grace: a follower gets one replica lag time to start fetching
            p.lastFetchNanos = nowNanos;
            progress.put(r, p);
        }
        hw = Math.min(hw, log.endOffset());
        recompute();
        return true;
    }

    /**
     * Makes this node a follower of {@code leader} at {@code newEpoch}.
     *
     * @return the new generation to start a fetcher for, or -1 if nothing changed
     */
    synchronized long becomeFollower(int leader, int newEpoch, List<Integer> newIsr, List<Integer> allReplicas) {
        replicas = allReplicas;
        isr = newIsr;
        if (role == Role.FOLLOWER && epoch == newEpoch && leaderId == leader && !failed) return -1;
        if (newEpoch < epoch) return -1;
        failWaiters(new NotLeaderException("leadership of " + tp + " changed"));
        generation++;
        role = Role.FOLLOWER;
        epoch = newEpoch;
        leaderId = leader;
        isrChangeInFlight = false;
        failed = false;
        progress.clear();
        return generation;
    }

    /** No leader known (or this node is not a replica any more): stop leading and fetching. */
    synchronized void stop(int newEpoch) {
        if (newEpoch < epoch) return;
        failWaiters(new LeaderNotAvailableException("no leader for " + tp));
        generation++;
        role = Role.NONE;
        epoch = newEpoch;
        leaderId = -1;
        progress.clear();
    }

    /** The controller rejected this leader's request: a newer epoch exists. Stop acting as leader. */
    synchronized void fence(int atEpoch) {
        if (role != Role.LEADER || epoch != atEpoch) return;
        failWaiters(new FencedLeaderEpochException("leader epoch " + atEpoch + " of " + tp + " was fenced"));
        generation++;
        role = Role.NONE;
        leaderId = -1;
        progress.clear();
    }

    synchronized void markFailed(String why) {
        failureReason = why;
        failed = true;
        failWaiters(new LeaderNotAvailableException("replica of " + tp + " failed: " + why));
    }

    // ---- leader side ----

    /** Throws unless this node leads {@code tp} at {@code viewEpoch} and has started that epoch. */
    synchronized void requireLeader(int viewEpoch) {
        if (role != Role.LEADER || epoch != viewEpoch) {
            throw new LeaderNotAvailableException("node " + self + " has not started leading " + tp + " at epoch " + viewEpoch);
        }
    }

    synchronized void requireMinIsr() {
        if (isr.size() < minIsr) {
            throw new NotEnoughReplicasException("ISR of " + tp + " has " + isr.size() + " members, min.insync is " + minIsr);
        }
    }

    /** Completes when the high watermark reaches {@code endOffset} (exclusive end of the appended records). */
    synchronized CompletableFuture<Void> awaitHighWatermark(long endOffset) {
        CompletableFuture<Void> f = new CompletableFuture<>();
        if (role != Role.LEADER) {
            f.completeExceptionally(new NotLeaderException("node " + self + " no longer leads " + tp));
            return f;
        }
        waiters.add(new Waiter(endOffset, f));
        recompute();
        return f;
    }

    /** Called when waiting timed out or was abandoned, so waiters do not accumulate. */
    synchronized void forget(CompletableFuture<Void> f) {
        waiters.removeIf(w -> w.future == f);
    }

    synchronized void refresh() {
        recompute();
    }

    /** HW = minimum log end offset over the ISR; never decreases. Completes the waiters it passes. */
    private void recompute() {
        if (role != Role.LEADER) return;
        long min = Long.MAX_VALUE;
        Set<Integer> counted = new HashSet<>(isr);
        counted.addAll(maybeInIsr);
        for (int r : counted) {
            long leo = r == self ? log.endOffset() : progress.containsKey(r) ? progress.get(r).leo : -1;
            min = Math.min(min, leo);
        }
        if (min != Long.MAX_VALUE && min > hw) hw = min;
        long h = hw;
        var it = waiters.iterator();
        while (it.hasNext()) {
            Waiter w = it.next();
            if (w.endOffset > h) continue;
            it.remove();
            if (isr.size() < minIsr) {
                w.future.completeExceptionally(new NotEnoughReplicasException(
                        "ISR of " + tp + " shrank to " + isr.size() + " after the append (min.insync " + minIsr + ")"));
            } else {
                w.future.complete(null);
            }
        }
    }

    private void failWaiters(RuntimeException e) {
        for (Waiter w : waiters) w.future.completeExceptionally(e);
        waiters.clear();
    }

    /**
     * Serves a follower's fetch. Validates the offset and the follower's last epoch against this leader's log
     * (a mismatch means the follower diverged and must reconcile), records its progress, advances the HW and
     * returns at most about {@code maxBytes} of records.
     *
     * @throws io.github.sukhmanaulakh18.streamcore.engine.log.OffsetOutOfRangeException offset or epoch mismatch
     */
    ReplicaFetchResponse fetch(ReplicaFetchRequest r, int viewEpoch, int maxBytes, long nowNanos) throws IOException {
        synchronized (this) {
            requireLeader(viewEpoch);
            if (!replicas.contains(r.replicaId()) || r.replicaId() == self) {
                throw new IllegalArgumentException("node " + r.replicaId() + " is not a follower of " + tp);
            }
            long leo = log.endOffset();
            if (r.fetchOffset() < log.startOffset() || r.fetchOffset() > leo) {
                throw new io.github.sukhmanaulakh18.streamcore.engine.log.OffsetOutOfRangeException(
                        "fetch offset " + r.fetchOffset() + " is outside [" + log.startOffset() + ", " + leo + "]");
            }
            if (r.lastFetchedEpoch() >= 0 && r.fetchOffset() > 0) {
                LeaderEpochCache.EpochEnd end = epochs.endOffsetFor(r.lastFetchedEpoch(), leo);
                if (end.epoch() != r.lastFetchedEpoch() || end.endOffset() < r.fetchOffset()) {
                    throw new io.github.sukhmanaulakh18.streamcore.engine.log.OffsetOutOfRangeException(
                            "follower log diverges: its last epoch " + r.lastFetchedEpoch() + " ends at " + end.endOffset()
                                    + " here, it fetches at " + r.fetchOffset());
                }
            }
            Progress p = progress.computeIfAbsent(r.replicaId(), k -> new Progress());
            // Caught up if it reached the end of the log now, or the end the log had at its previous fetch.
            boolean caughtUp = r.fetchOffset() >= leo
                    || (p.leaderLeoAtLastFetch >= 0 && r.fetchOffset() >= p.leaderLeoAtLastFetch);
            if (caughtUp) p.lastCaughtUpNanos = nowNanos;
            p.leaderLeoAtLastFetch = leo;
            p.lastFetchNanos = nowNanos;
            p.leo = r.fetchOffset();
            recompute();
        }
        List<Record> recs = log.read(r.fetchOffset(), maxBytes);
        List<FetchedRecord> out = new ArrayList<>(recs.size());
        for (Record rec : recs) out.add(new FetchedRecord(rec.offset(), rec.timestamp(), rec.key(), rec.value()));
        return new ReplicaFetchResponse(hw, log.startOffset(), boundaries(r.fetchOffset(), recs), List.copyOf(out));
    }

    /** Epochs that cover {@code recs}: the first record's epoch, then every epoch that starts inside. */
    private List<EpochBoundary> boundaries(long first, List<Record> recs) {
        if (recs.isEmpty()) return List.of();
        long last = recs.getLast().offset();
        List<EpochBoundary> out = new ArrayList<>();
        List<LeaderEpochCache.EpochEntry> entries = epochs.entries();
        int firstIdx = -1;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).startOffset() <= first) firstIdx = i;
        }
        if (firstIdx >= 0) out.add(new EpochBoundary(entries.get(firstIdx).epoch(), first));
        for (int i = firstIdx + 1; i < entries.size(); i++) {
            LeaderEpochCache.EpochEntry e = entries.get(i);
            if (e.startOffset() > first && e.startOffset() <= last) out.add(new EpochBoundary(e.epoch(), e.startOffset()));
        }
        return out;
    }

    synchronized LeaderEpochCache.EpochEnd endOffsetFor(int viewEpoch, int requestedEpoch) {
        requireLeader(viewEpoch);
        return epochs.endOffsetFor(requestedEpoch, log.endOffset());
    }

    /** Decides whether the leader should shrink or grow the ISR; at most one change in flight. */
    synchronized IsrProposal proposeIsrChange(long nowNanos, long lagNanos) {
        if (role != Role.LEADER || isrChangeInFlight) return null;
        List<Integer> next = new ArrayList<>();
        for (int r : isr) {
            if (r == self) {
                next.add(r);
                continue;
            }
            Progress p = progress.get(r);
            if (p != null && nowNanos - p.lastCaughtUpNanos <= lagNanos) next.add(r);
        }
        for (int r : replicas) {
            if (next.contains(r) || r == self) continue;
            Progress p = progress.get(r);
            // Caught up to the HW and fetching recently: safe to count it again.
            if (p != null && p.leo >= hw && p.leo >= 0 && nowNanos - p.lastFetchNanos <= lagNanos) next.add(r);
        }
        // With an unanswered proposal, propose even an unchanged ISR: the answer settles who is in it.
        if (maybeInIsr.isEmpty() && new HashSet<>(next).equals(new HashSet<>(isr))) return null;
        isrChangeInFlight = true;
        maybeInIsr.addAll(next);
        return new IsrProposal(List.copyOf(next), epoch);
    }

    /** The controller answered the proposal. {@code accepted == null} means it could not be reached. */
    synchronized void isrChangeDone(IsrProposal proposal, Boolean accepted) {
        if (epoch == proposal.epoch()) isrChangeInFlight = false;
        if (accepted == null || role != Role.LEADER || epoch != proposal.epoch()) return;
        if (accepted) {
            isr = proposal.isr();
            maybeInIsr.clear();
            recompute();
        }
    }

    // ---- follower side ----

    /**
     * Appends the leader's records, preserving offsets and timestamps, records the epoch boundaries and takes
     * over the leader's high watermark capped at the local end of log.
     *
     * @return false if the response no longer applies (role changed, or the log moved): the caller reconciles
     */
    synchronized boolean applyFetched(long gen, long expectedLeo, ReplicaFetchResponse r) throws IOException {
        if (!isFollowerGeneration(gen) || log.endOffset() != expectedLeo) return false;
        if (!r.records().isEmpty()) {
            List<Log.Entry> entries = new ArrayList<>(r.records().size());
            long next = expectedLeo;
            for (FetchedRecord f : r.records()) {
                if (f.offset() != next) throw new IllegalStateException("leader sent offset " + f.offset() + ", expected " + next);
                entries.add(new Log.Entry(f.timestamp(), f.key(), f.value()));
                next++;
            }
            long base = log.append(entries);
            if (base != expectedLeo) throw new IllegalStateException("append landed at " + base + ", expected " + expectedLeo);
            for (EpochBoundary b : r.boundaries()) epochs.assign(b.epoch(), b.firstOffset());
        }
        long capped = Math.min(r.highWatermark(), log.endOffset());
        if (capped > hw) hw = capped;
        return true;
    }

    /** Truncates divergent records. Refuses (fail-stop) to cut below the high watermark. */
    synchronized void truncateFollower(long gen, long target) throws IOException {
        if (!isFollowerGeneration(gen)) return;
        if (target >= log.endOffset()) return;
        if (target < hw) {
            throw new IllegalStateException("refusing to truncate " + tp + " to " + target + ", below the high watermark " + hw);
        }
        log.truncateTo(target);
        epochs.truncateFromEnd(target);
    }

    /** Fresh state of the log for a follower reconcile, read under the lock so it is consistent. */
    synchronized long[] followerPosition() {
        return new long[] {log.endOffset(), epochs.latestEpoch(), hw};
    }

    /** Checkpoint helper: wraps checked exceptions of {@link #becomeLeader} for listener callers. */
    boolean becomeLeaderUnchecked(int newEpoch, List<Integer> newIsr, List<Integer> allReplicas, long nowNanos) {
        try {
            return becomeLeader(newEpoch, newIsr, allReplicas, nowNanos);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
