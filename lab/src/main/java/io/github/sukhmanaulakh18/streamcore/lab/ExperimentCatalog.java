package io.github.sukhmanaulakh18.streamcore.lab;

import io.github.sukhmanaulakh18.streamcore.labsample.SampleBug;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The nine experiments with their defaults, limits, invariants and the seeded bugs they are designed to catch.
 * The defaults are small on purpose (a run takes 10 to 30 seconds, a few hundred events) so the whole catalogue fits
 * in CI; raise them with {@code --set} within the limits.
 */
public final class ExperimentCatalog {

    /** Hard limits shared by every experiment (ADR-0020). */
    public static final int MAX_DURATION_SECONDS = 900;
    public static final int DEFAULT_DURATION_SECONDS = 120;
    public static final int MAX_EVENTS = 1_000_000;
    public static final int MAX_RATE_PER_SECOND = 10_000;

    private static final List<Experiment> EXPERIMENTS = build();

    private ExperimentCatalog() {}

    public static List<Experiment> experiments() {
        return EXPERIMENTS;
    }

    public static Experiment get(ExperimentId id) {
        return EXPERIMENTS.stream().filter(e -> e.id().equals(id.id())).findFirst().orElseThrow();
    }

    public static List<SampleBugInfo> sampleBugs() {
        return Arrays.stream(SampleBug.values()).map(b -> new SampleBugInfo(b.id(), b.description())).toList();
    }

    /** Serialises to the {@code SampleBug} schema of the API contract. */
    public record SampleBugInfo(String id, String description) {}

    /**
     * Applies overrides to the defaults. Values may be numbers or numeric strings (the CLI passes strings).
     *
     * @throws IllegalArgumentException for an unknown key, a value that is not a number, or one above its limit
     */
    public static RunConfig resolve(ExperimentId id, Map<String, Object> overrides) {
        Experiment e = get(id);
        Map<String, Object> out = new TreeMap<>(e.defaults());
        for (Map.Entry<String, Object> o : overrides.entrySet()) {
            Object def = e.defaults().get(o.getKey());
            if (def == null) {
                throw new IllegalArgumentException("Unknown setting '" + o.getKey() + "' for experiment " + e.id()
                        + ". Known: " + e.defaults().keySet());
            }
            Object v = coerce(o.getKey(), o.getValue(), def);
            double d = ((Number) v).doubleValue();
            if (d < 0 || Double.isNaN(d)) {
                throw new IllegalArgumentException("Setting '" + o.getKey() + "' must not be negative");
            }
            Object max = e.limits().get(o.getKey());
            if (max != null && d > ((Number) max).doubleValue()) {
                throw new IllegalArgumentException("Setting '" + o.getKey() + "' is " + o.getValue()
                        + ", above its limit " + max);
            }
            out.put(o.getKey(), v);
        }
        RunConfig cfg = new RunConfig(out);
        requireAtLeast(cfg, "partitions", 1);
        requireAtLeast(cfg, "keys", 1);
        requireAtLeast(cfg, "ratePerSecond", 1);
        // Zero here would produce a run with nothing to judge (or one that is over before it starts).
        requireAtLeast(cfg, "maxDurationSeconds", 1);
        requireAtLeast(cfg, "baselineEvents", 1);
        if (id == ExperimentId.INVALID_SCHEMA && cfg.decimal("invalidRatio") <= 0) {
            throw new IllegalArgumentException("Setting 'invalidRatio' must be greater than 0: without invalid events "
                    + "the experiment has nothing to judge");
        }
        if (cfg.has("events") && id != ExperimentId.BURST) {
            requireAtLeast(cfg, "events", 1);
        }
        if (id == ExperimentId.BURST) {
            long total = Math.round((double) cfg.integer("ratePerSecond")
                    * (cfg.integer("leadSeconds") + cfg.integer("tailSeconds")
                            + (double) cfg.integer("burstMultiplier") * cfg.integer("burstSeconds")));
            if (total > MAX_EVENTS) {
                throw new IllegalArgumentException("The burst would send " + total + " events, above the limit "
                        + MAX_EVENTS);
            }
        }
        return cfg;
    }

    private static void requireAtLeast(RunConfig cfg, String key, int min) {
        if (cfg.has(key) && cfg.integer(key) < min) {
            throw new IllegalArgumentException("Setting '" + key + "' must be at least " + min);
        }
    }

    private static Object coerce(String key, Object value, Object def) {
        Number n;
        if (value instanceof Number num) {
            n = num;
        } else if (value instanceof String s) {
            try {
                n = Double.parseDouble(s.trim());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Setting '" + key + "' must be a number, got '" + s + "'");
            }
        } else {
            throw new IllegalArgumentException("Setting '" + key + "' must be a number");
        }
        if (def instanceof Double) {
            return n.doubleValue();
        }
        if (n.doubleValue() != Math.rint(n.doubleValue())) {
            throw new IllegalArgumentException("Setting '" + key + "' must be a whole number");
        }
        return def instanceof Long ? (Object) n.longValue() : (Object) n.intValue();
    }

    // ---- the catalogue ----

    private static List<Experiment> build() {
        List<Experiment> l = new ArrayList<>();
        l.add(exp(ExperimentId.DUPLICATE, "Duplicate delivery",
                "Re-produces a share of the records (same key, sequence and checksum), as a retrying producer or a "
                        + "replay would. The consumer must produce one effect per event.",
                List.of(Invariant.NO_DUPLICATES, Invariant.NO_LOSS), List.of(SampleBug.NOT_IDEMPOTENT),
                map("events", 300, "ratePerSecond", 300, "duplicateRatio", 0.3), map("duplicateRatio", 1.0)));
        l.add(exp(ExperimentId.DELAY, "Delayed records",
                "Produces a share of the records late, with their original (older) timestamps, so later sequence "
                        + "numbers of a key reach the log before earlier ones. Effects must follow the log order of "
                        + "each key and partition, and every event must be processed within the latency bound.",
                List.of(Invariant.PER_KEY_ORDER, Invariant.NO_LOSS, Invariant.BOUNDED_LATENCY),
                List.of(SampleBug.PARALLEL_BREAKS_ORDER),
                map("events", 400, "ratePerSecond", 2000, "delayedRatio", 0.25, "delayMs", 1500,
                        "latencyThresholdMs", 30_000),
                map("delayedRatio", 1.0, "delayMs", 60_000, "latencyThresholdMs", 600_000)));
        l.add(exp(ExperimentId.REORDER, "Reorder across partitions",
                "Writes a share of the keys to two partitions and produces a later sequence number before the "
                        + "earlier one. Order across partitions is not guaranteed by Kafka; the invariant checks the "
                        + "order Kafka does guarantee: for each key and partition, effects follow the log offsets.",
                List.of(Invariant.PER_KEY_ORDER, Invariant.NO_LOSS), List.of(SampleBug.PARALLEL_BREAKS_ORDER),
                map("events", 400, "ratePerSecond", 2000, "splitKeyRatio", 0.5, "reorderDelayMs", 100),
                map("splitKeyRatio", 1.0, "reorderDelayMs", 10_000)));
        l.add(exp(ExperimentId.INVALID_SCHEMA, "Invalid schema",
                "Mixes malformed JSON, missing fields, wrong types and bad checksums into the stream. Invalid "
                        + "records must end up in the DLQ, never in the effects, and must not stop valid records.",
                List.of(Invariant.INVALID_TO_DLQ, Invariant.NO_LOSS), List.of(SampleBug.CRASH_ON_INVALID),
                map("events", 300, "ratePerSecond", 300, "invalidRatio", 0.2), map("invalidRatio", 1.0)));
        l.add(exp(ExperimentId.SLOW_CONSUMER, "Slow consumer",
                "Makes every record slow to process while a backlog is waiting. A consumer that processes inside its "
                        + "poll loop is thrown out of the group; a correct one keeps polling and committing. The "
                        + "group lag must reach zero within the recovery time.",
                List.of(Invariant.LAG_RECOVERS, Invariant.NO_LOSS), List.of(SampleBug.SLOW_POLL_LOOP),
                map("events", 120, "ratePerSecond", 2000, "processingDelayMs", 80, "recoverySeconds", 40),
                map("processingDelayMs", 10_000, "recoverySeconds", 600)));
        l.add(exp(ExperimentId.CONSUMER_CRASH, "Consumer crash",
                "Kills the consumer in the middle of a batch (nothing committed, work half done) and starts a new "
                        + "instance in the same group. Every event must have exactly one effect.",
                List.of(Invariant.NO_LOSS, Invariant.NO_DUPLICATES),
                List.of(SampleBug.COMMIT_BEFORE_PROCESS, SampleBug.NOT_IDEMPOTENT),
                map("events", 300, "ratePerSecond", 1000, "processingDelayMs", 15, "crashAfterEvents", 60),
                map("processingDelayMs", 10_000)));
        l.add(exp(ExperimentId.DEPENDENCY_FAILURE, "Dependency failure",
                "Puts Toxiproxy between the consumer and its pricing dependency and adds latency, then a timeout "
                        + "(connection held and cut) for a few seconds. The consumer must retry with a timeout, lose "
                        + "nothing, and make progress after the outage. Needs a Toxiproxy.",
                List.of(Invariant.NO_LOSS, Invariant.PROGRESS_AFTER_OUTAGE), List.of(SampleBug.NO_DEPENDENCY_TIMEOUT),
                map("events", 250, "ratePerSecond", 25, "outageStartSeconds", 2, "outageSeconds", 5, "latencyMs", 800,
                        "progressSeconds", 15),
                map("outageSeconds", 120, "outageStartSeconds", 120, "latencyMs", 30_000, "progressSeconds", 300)));
        l.add(exp(ExperimentId.BURST, "Burst",
                "Raises the produce rate tenfold for a few seconds while records take time to process. Latency must "
                        + "stay bounded and the lag must recover once the burst is over. The number of events is "
                        + "rate x (lead + tail + multiplier x burst).",
                List.of(Invariant.BOUNDED_LATENCY, Invariant.LAG_RECOVERS, Invariant.NO_LOSS),
                List.of(SampleBug.SLOW_POLL_LOOP),
                map("ratePerSecond", 4, "burstMultiplier", 10, "burstSeconds", 3, "leadSeconds", 2, "tailSeconds", 1,
                        "processingDelayMs", 80, "maxPollIntervalMs", 3000, "latencyThresholdMs", 30_000, "recoverySeconds", 40),
                map("burstMultiplier", 100, "burstSeconds", 300, "leadSeconds", 300, "tailSeconds", 300,
                        "processingDelayMs", 10_000, "latencyThresholdMs", 600_000, "recoverySeconds", 600)));
        l.add(exp(ExperimentId.SATURATION, "Saturation",
                "Produces faster than the consumer can process. Memory is judged by the number of records the "
                        + "consumer holds in memory, which must stay under a fixed bound; the lag grows in Kafka, "
                        + "not in the consumer's heap. The heap change is reported as a measurement.",
                List.of(Invariant.BOUNDED_MEMORY), List.of(SampleBug.UNBOUNDED_BUFFER),
                map("events", 3000, "ratePerSecond", 1500, "processingDelayMs", 5, "maxBufferedRecords", 1000,
                        "settleSeconds", 2),
                map("processingDelayMs", 10_000, "maxBufferedRecords", 10_000_000, "settleSeconds", 600)));
        return List.copyOf(l);
    }

    private static Experiment exp(ExperimentId id, String name, String description, List<Invariant> invariants,
            List<SampleBug> catches, Map<String, Object> specific, Map<String, Object> specificLimits) {
        Map<String, Object> defaults = new TreeMap<>();
        defaults.put("partitions", 3);
        defaults.put("keys", 12);
        defaults.put("seed", 42L);
        defaults.put("baselineEvents", 60);
        defaults.put("maxDurationSeconds", DEFAULT_DURATION_SECONDS);
        defaults.put("stallSeconds", 6);
        defaults.put("maxPollIntervalMs", 5000);
        defaults.put("processingDelayMs", 0);
        defaults.putAll(specific);
        Map<String, Object> limits = new TreeMap<>();
        limits.put("partitions", 12);
        limits.put("keys", 10_000);
        limits.put("baselineEvents", 10_000);
        limits.put("maxDurationSeconds", MAX_DURATION_SECONDS);
        limits.put("stallSeconds", 120);
        limits.put("maxPollIntervalMs", 600_000);
        limits.put("ratePerSecond", MAX_RATE_PER_SECOND);
        if (specific.containsKey("events")) {
            limits.put("events", MAX_EVENTS);
        }
        limits.putAll(specificLimits);
        return new Experiment(id.id(), name, description, invariants.stream().map(Invariant::id).toList(),
                catches.stream().map(SampleBug::id).toList(), new LinkedHashMap<>(defaults), new LinkedHashMap<>(limits));
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }
}
