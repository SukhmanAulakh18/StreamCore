package io.github.sukhmanaulakh18.streamcore.lab;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The invariant checks. They are pure functions of the recorded effects (and DLQ keys, and a few measured values), so
 * a consumer cannot pass by logging success without doing the work. Thresholds are arguments, never hidden.
 */
final class Invariants {
    private static final int EXAMPLES = 10;

    static final String NOTHING_TO_JUDGE = "nothing to judge";

    private Invariants() {}

    /** An invariant with zero events to judge must not pass vacuously. */
    private static InvariantResult nothingToJudge(Invariant i, String what) {
        return new InvariantResult(i.id(), false, ev("reason", NOTHING_TO_JUDGE, "judged", what + ": 0"));
    }

    /**
     * A run that was stopped by a limit before its plan finished proves nothing: a pass becomes a failure that says so.
     * (The report status model has only passed/failed, which the control plane stores as is.)
     */
    static InvariantResult inconclusive(InvariantResult r, String limitHit) {
        if (!r.passed()) {
            return r;
        }
        Map<String, Object> e = new LinkedHashMap<>(r.evidence());
        e.put("inconclusive", true);
        e.put("reason", "run stopped by limit '" + limitHit + "' before the plan finished; the result is inconclusive");
        return new InvariantResult(r.invariant(), false, e);
    }

    /** Every expected (key, seq) has at least one effect with the right checksum. */
    static InvariantResult noLoss(String experimentId, Map<String, Long> validPerKey, List<Effect> effects) {
        if (validPerKey.values().stream().mapToLong(Long::longValue).sum() == 0) {
            return nothingToJudge(Invariant.NO_LOSS, "expected events");
        }
        Set<String> present = new HashSet<>();
        for (Effect e : effects) {
            if (e.checksum().equals(EventGenerator.expectedChecksum(experimentId, e.key(), e.seq()))) {
                present.add(e.key() + "#" + e.seq());
            }
        }
        long expected = 0;
        long missing = 0;
        List<String> examples = new ArrayList<>();
        for (Map.Entry<String, Long> k : new java.util.TreeMap<>(validPerKey).entrySet()) {
            for (long s = 0; s < k.getValue(); s++) {
                expected++;
                if (!present.contains(k.getKey() + "#" + s)) {
                    missing++;
                    if (examples.size() < EXAMPLES) {
                        examples.add(k.getKey() + "#" + s);
                    }
                }
            }
        }
        return new InvariantResult(Invariant.NO_LOSS.id(), missing == 0,
                ev("expectedEvents", expected, "eventsWithEffect", expected - missing, "missingEvents", missing,
                        "missingExamples", examples));
    }

    /** No (key, seq) has more than one effect row. */
    static InvariantResult noDuplicates(List<Effect> effects) {
        if (effects.isEmpty()) {
            return nothingToJudge(Invariant.NO_DUPLICATES, "effects");
        }
        Map<String, Integer> count = new HashMap<>();
        for (Effect e : effects) {
            count.merge(e.key() + "#" + e.seq(), 1, Integer::sum);
        }
        long duplicated = 0;
        long extraRows = 0;
        List<String> examples = new ArrayList<>();
        for (Map.Entry<String, Integer> c : new java.util.TreeMap<>(count).entrySet()) {
            if (c.getValue() > 1) {
                duplicated++;
                extraRows += c.getValue() - 1;
                if (examples.size() < EXAMPLES) {
                    examples.add(c.getKey() + " x" + c.getValue());
                }
            }
        }
        return new InvariantResult(Invariant.NO_DUPLICATES.id(), duplicated == 0,
                ev("effectRows", effects.size(), "eventsWithDuplicates", duplicated, "extraRows", extraRows,
                        "duplicateExamples", examples));
    }

    /**
     * For every (key, partition), effects, in the order they were written, have strictly increasing Kafka offsets.
     * This is the order Kafka guarantees (per partition). Order across partitions is not claimed; the number of
     * sequence-number inversions across partitions is reported as a measurement of how strong the fault was.
     */
    static InvariantResult perKeyOrder(List<Effect> effects) {
        if (effects.isEmpty()) {
            return nothingToJudge(Invariant.PER_KEY_ORDER, "effects");
        }
        Map<String, Long> lastOffset = new HashMap<>();
        Map<String, Long> lastSeq = new HashMap<>();
        long violations = 0;
        long seqInversions = 0;
        Set<String> groups = new HashSet<>();
        List<String> examples = new ArrayList<>();
        for (Effect e : effects) {
            String g = e.key() + "@" + e.partition();
            groups.add(g);
            Long prev = lastOffset.put(g, e.offset());
            if (prev != null && e.offset() < prev) {
                violations++;
                if (examples.size() < EXAMPLES) {
                    examples.add(e.key() + " partition " + e.partition() + ": offset " + e.offset() + " (seq "
                            + e.seq() + ") applied after offset " + prev);
                }
            }
            Long ps = lastSeq.put(e.key(), e.seq());
            if (ps != null && e.seq() < ps) {
                seqInversions++;
            }
        }
        return new InvariantResult(Invariant.PER_KEY_ORDER.id(), violations == 0,
                ev("keyPartitionPairsChecked", groups.size(), "orderViolations", violations,
                        "violationExamples", examples, "seqInversionsAnyPartition", seqInversions));
    }

    /** Every invalid record is in the DLQ and none of them has an effect. */
    static InvariantResult invalidToDlq(Set<String> invalidKeys, Set<String> dlqKeys, List<Effect> effects) {
        if (invalidKeys.isEmpty()) {
            return nothingToJudge(Invariant.INVALID_TO_DLQ, "invalid records sent");
        }
        List<String> missing = new ArrayList<>();
        long missingCount = 0;
        for (String k : new java.util.TreeSet<>(invalidKeys)) {
            if (!dlqKeys.contains(k)) {
                missingCount++;
                if (missing.size() < EXAMPLES) {
                    missing.add(k);
                }
            }
        }
        long withEffect = effects.stream().filter(e -> invalidKeys.contains(e.key())).count();
        return new InvariantResult(Invariant.INVALID_TO_DLQ.id(), missingCount == 0 && withEffect == 0,
                ev("invalidRecordsSent", invalidKeys.size(), "inDlq", invalidKeys.size() - missingCount,
                        "missingFromDlq", missingCount, "missingExamples", missing, "invalidWithEffect", withEffect));
    }

    /** All events processed, and the 99th percentile of (effect time - produce time) is within the threshold. */
    static InvariantResult boundedLatency(Map<String, Long> validPerKey, List<Effect> effects, long thresholdMs) {
        Map<String, Long> first = new HashMap<>();
        for (Effect e : effects) {
            first.putIfAbsent(e.key() + "#" + e.seq(), Math.max(0, e.processedAtMs() - e.producedAtMs()));
        }
        long expected = validPerKey.values().stream().mapToLong(Long::longValue).sum();
        long[] lat = first.values().stream().mapToLong(Long::longValue).sorted().toArray();
        long missing = Math.max(0, expected - lat.length);
        long p50 = percentile(lat, 0.50);
        long p99 = percentile(lat, 0.99);
        long max = lat.length == 0 ? 0 : lat[lat.length - 1];
        boolean ok = missing == 0 && lat.length > 0 && p99 <= thresholdMs;
        return new InvariantResult(Invariant.BOUNDED_LATENCY.id(), ok,
                ev("expectedEvents", expected, "processedEvents", lat.length, "neverProcessed", missing,
                        "latencyMsP50", p50, "latencyMsP99", p99, "latencyMsMax", max, "thresholdMsP99", thresholdMs));
    }

    /** The consumer group's lag reached zero within the recovery time after production ended. */
    static InvariantResult lagRecovers(Long recoveryMs, long thresholdMs, long lagAtEnd) {
        boolean ok = recoveryMs != null && recoveryMs <= thresholdMs;
        Map<String, Object> e = ev("thresholdMs", thresholdMs, "lagAtEnd", lagAtEnd);
        e.put("recoveryMs", recoveryMs);
        return new InvariantResult(Invariant.LAG_RECOVERS.id(), ok, e);
    }

    /** The most records the consumer held in memory stayed within the bound. */
    static InvariantResult boundedMemory(long maxBuffered, long limit, long heapDeltaBytes, long samples) {
        if (samples == 0) {
            return nothingToJudge(Invariant.BOUNDED_MEMORY, "memory samples");
        }
        return new InvariantResult(Invariant.BOUNDED_MEMORY.id(), maxBuffered <= limit,
                ev("maxBufferedRecords", maxBuffered, "limitBufferedRecords", limit, "samples", samples,
                        "heapDeltaBytes", heapDeltaBytes));
    }

    /** At least one effect was written within the threshold after the dependency came back. */
    static InvariantResult progressAfterOutage(List<Effect> effects, long outageEndMs, long thresholdMs) {
        long firstAfter = -1;
        long after = 0;
        for (Effect e : effects) {
            if (e.processedAtMs() >= outageEndMs) {
                after++;
                if (firstAfter < 0 || e.processedAtMs() < firstAfter) {
                    firstAfter = e.processedAtMs();
                }
            }
        }
        Long delay = firstAfter < 0 ? null : firstAfter - outageEndMs;
        boolean ok = delay != null && delay <= thresholdMs;
        Map<String, Object> e = ev("effectsAfterOutage", after, "thresholdMs", thresholdMs);
        e.put("firstEffectAfterOutageMs", delay);
        return new InvariantResult(Invariant.PROGRESS_AFTER_OUTAGE.id(), ok, e);
    }

    static long percentile(long[] sorted, double q) {
        if (sorted.length == 0) {
            return 0;
        }
        int idx = (int) Math.min(sorted.length - 1, Math.ceil(q * sorted.length) - 1);
        return sorted[Math.max(0, idx)];
    }

    private static Map<String, Object> ev(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }
}
