package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Offline checker for a recorded fault-test history of one partition. It works on plain data (no cluster, no
 * sockets), so it is unit-tested with synthetic histories.
 *
 * <p>Asserted (a violation is returned): no acknowledged {@code acks=all} record lost or moved, offsets unique and
 * contiguous, every replica identical up to the final high watermark, consumers never past the high watermark they
 * were told and never seeing a record that is not in the final committed log, per-producer order of acknowledged
 * records, the high watermark of one node in one leader epoch never decreasing, and no sampled high watermark above
 * the final one (committed data cannot vanish).
 *
 * <p>Counted, never asserted: {@code acks=1} records that are not in the final log, duplicates (the engine has no
 * idempotent producer, so a retry can append twice), duplicates that landed out of order, and high watermark
 * decreases of one node and epoch across a restart of that node.
 */
final class HistoryChecker {
    private HistoryChecker() {}

    static final short ACKS_ONE = 1;
    static final short ACKS_ALL = -1;

    /** A record as stored: key and value are the UTF-8 text the workload wrote. */
    record Rec(long offset, long timestamp, String key, String value) {}

    /** A produce the client saw succeed. */
    record Ack(int producer, long seq, short acks, long offset, long atNanos) {}

    /** A record a consumer read, with the high watermark the fetch response reported. */
    record Obs(int consumer, long offset, String value, long reportedHw, long atNanos) {}

    /** The high watermark of a node that was the leader of {@code epoch} in view of its own metadata. */
    record HwSample(int node, int epoch, int incarnation, long hw, long atNanos) {}

    /** One replica's records below the final high watermark. */
    record ReplicaLog(int node, List<Rec> records) {}

    record History(
            List<Ack> acks,
            List<Obs> observations,
            List<HwSample> hwSamples,
            List<ReplicaLog> replicas,
            int leader,
            long finalHw) {}

    record Stats(
            int ackedAll,
            int ackedOne,
            int lostAckedOne,
            int duplicates,
            int outOfOrderDuplicates,
            int hwRegressionsAcrossRestart,
            int committedRecords,
            int observations) {}

    record Result(List<String> violations, Stats stats) {
        boolean ok() {
            return violations.isEmpty();
        }
    }

    /** Value written by the workload: {@code p<producer>-<seq>}. */
    static String value(int producer, long seq) {
        return "p" + producer + "-" + seq;
    }

    /** {producer, seq} of a workload value, or null if it does not parse. */
    static long[] parse(String value) {
        try {
            if (!value.startsWith("p")) return null;
            int dash = value.indexOf('-');
            return new long[] {Long.parseLong(value.substring(1, dash)), Long.parseLong(value.substring(dash + 1))};
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static final int MAX_LISTED = 8;

    static Result check(History h) {
        List<String> v = new ArrayList<>();
        ReplicaLog leaderLog = h.replicas().stream().filter(r -> r.node() == h.leader()).findFirst().orElse(null);
        if (leaderLog == null) {
            v.add("no log of the final leader " + h.leader() + " was captured");
            return new Result(v, new Stats(0, 0, 0, 0, 0, 0, 0, 0));
        }
        List<Rec> committed = leaderLog.records();

        // 1. Offsets unique, monotonic and contiguous, and covering the final HW.
        for (int i = 0; i < committed.size(); i++) {
            long expected = committed.getFirst().offset() + i;
            if (committed.get(i).offset() != expected) {
                v.add("offsets of leader " + h.leader() + " not contiguous at index " + i + ": expected " + expected
                        + " but found " + committed.get(i));
                break;
            }
        }
        if (!committed.isEmpty() && committed.getFirst().offset() + committed.size() != h.finalHw()) {
            v.add("leader " + h.leader() + " returned " + committed.size() + " records below final HW " + h.finalHw());
        }

        // 2. Every replica agrees with the leader at every offset below the final HW.
        for (ReplicaLog r : h.replicas()) {
            if (r.node() == h.leader()) continue;
            List<Rec> other = r.records();
            if (other.size() != committed.size()) {
                v.add("replica " + r.node() + " has " + other.size() + " records below HW " + h.finalHw() + " but leader "
                        + h.leader() + " has " + committed.size());
            }
            int listed = 0;
            for (int i = 0; i < Math.min(other.size(), committed.size()); i++) {
                if (!other.get(i).equals(committed.get(i)) && listed++ < MAX_LISTED) {
                    v.add("replica " + r.node() + " differs from leader " + h.leader() + " at offset "
                            + committed.get(i).offset() + ": " + other.get(i) + " vs " + committed.get(i));
                }
            }
        }

        // 3. Occurrences of each (producer, seq) in the committed log.
        Map<String, List<Long>> where = new HashMap<>();
        Map<Long, Long> lastSeqOfProducer = new HashMap<>();
        int duplicates = 0;
        int outOfOrderDuplicates = 0;
        for (Rec r : committed) {
            long[] ps = parse(r.value());
            if (ps == null) continue;
            List<Long> list = where.computeIfAbsent(r.value(), k -> new ArrayList<>());
            if (!list.isEmpty()) duplicates++;
            list.add(r.offset());
            Long last = lastSeqOfProducer.get(ps[0]);
            if (last != null && ps[1] < last) outOfOrderDuplicates++;
            if (last == null || ps[1] > last) lastSeqOfProducer.put(ps[0], ps[1]);
        }

        // 4. Acknowledged writes.
        int ackedAll = 0;
        int ackedOne = 0;
        int lostOne = 0;
        int listedLost = 0;
        Map<Integer, TreeMap<Long, Long>> allOffsetsBySeq = new HashMap<>();
        for (Ack a : h.acks()) {
            List<Long> at = where.get(value(a.producer(), a.seq()));
            if (a.acks() == ACKS_ALL) {
                ackedAll++;
                if (at == null) {
                    if (listedLost++ < MAX_LISTED) {
                        v.add("LOST acknowledged acks=all record " + value(a.producer(), a.seq()) + " (acked at offset "
                                + a.offset() + ") is not in the committed log");
                    }
                } else if (!at.contains(a.offset())) {
                    if (listedLost++ < MAX_LISTED) {
                        v.add("acknowledged acks=all record " + value(a.producer(), a.seq()) + " was acked at offset "
                                + a.offset() + " but the committed log has it at " + at);
                    }
                }
                allOffsetsBySeq.computeIfAbsent(a.producer(), k -> new TreeMap<>()).merge(a.seq(), a.offset(), Math::max);
            } else {
                ackedOne++;
                if (at == null) lostOne++;
            }
        }

        // 5. Per-producer order of acknowledged acks=all records: higher seq, higher offset.
        for (Map.Entry<Integer, TreeMap<Long, Long>> e : allOffsetsBySeq.entrySet()) {
            long prevSeq = -1;
            long prevOffset = -1;
            for (Map.Entry<Long, Long> s : e.getValue().entrySet()) {
                if (prevSeq >= 0 && s.getValue() <= prevOffset) {
                    v.add("producer " + e.getKey() + " order broken: seq " + prevSeq + " acked at offset " + prevOffset
                            + " but later seq " + s.getKey() + " acked at offset " + s.getValue());
                    break;
                }
                prevSeq = s.getKey();
                prevOffset = s.getValue();
            }
        }

        // 6. Consumers.
        int listedObs = 0;
        for (Obs o : h.observations()) {
            if (o.offset() >= o.reportedHw() && listedObs++ < MAX_LISTED) {
                v.add("consumer " + o.consumer() + " read offset " + o.offset() + " at or above the HW " + o.reportedHw()
                        + " its fetch reported");
            }
            Rec c = o.offset() >= 0 && o.offset() < committed.size() ? committed.get((int) o.offset()) : null;
            if ((c == null || !c.value().equals(o.value())) && listedObs++ < MAX_LISTED) {
                v.add("consumer " + o.consumer() + " read " + o.value() + " at offset " + o.offset()
                        + " which is not in the final committed log (" + (c == null ? "offset absent" : "log has " + c.value())
                        + ")");
            }
        }

        // 7. High watermark samples.
        record Key(int node, int epoch) {}
        Map<Key, Map<Integer, List<HwSample>>> byKey = new HashMap<>();
        long maxSample = -1;
        for (HwSample s : h.hwSamples()) {
            byKey.computeIfAbsent(new Key(s.node(), s.epoch()), k -> new HashMap<>())
                    .computeIfAbsent(s.incarnation(), k -> new ArrayList<>())
                    .add(s);
            maxSample = Math.max(maxSample, s.hw());
        }
        int regressions = 0;
        int listedHw = 0;
        for (Map.Entry<Key, Map<Integer, List<HwSample>>> e : byKey.entrySet()) {
            long lastOfPrevIncarnation = -1;
            for (int inc : new TreeMap<>(e.getValue()).keySet()) {
                List<HwSample> list = new ArrayList<>(e.getValue().get(inc));
                list.sort((a, b) -> Long.compare(a.atNanos(), b.atNanos()));
                long prev = -1;
                for (HwSample s : list) {
                    if (s.hw() < prev && listedHw++ < MAX_LISTED) {
                        v.add("HW decreased on node " + s.node() + " in leader epoch " + s.epoch() + " (same run of the node): "
                                + prev + " -> " + s.hw());
                    }
                    prev = Math.max(prev, s.hw());
                }
                if (lastOfPrevIncarnation >= 0 && !list.isEmpty() && list.getFirst().hw() < lastOfPrevIncarnation) regressions++;
                lastOfPrevIncarnation = Math.max(lastOfPrevIncarnation, prev);
            }
        }
        if (maxSample > h.finalHw()) {
            v.add("a leader reported HW " + maxSample + " but the final committed log ends at " + h.finalHw()
                    + ": committed records vanished");
        }

        return new Result(v, new Stats(ackedAll, ackedOne, lostOne, duplicates, outOfOrderDuplicates, regressions,
                committed.size(), h.observations().size()));
    }
}
