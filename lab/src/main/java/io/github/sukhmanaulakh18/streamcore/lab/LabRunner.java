package io.github.sukhmanaulakh18.streamcore.lab;

import io.github.sukhmanaulakh18.streamcore.labsample.OrderProcessor;
import io.github.sukhmanaulakh18.streamcore.labsample.PricingService;
import io.github.sukhmanaulakh18.streamcore.labsample.SampleBug;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.serialization.ByteArraySerializer;

/**
 * Runs one experiment (ADR-0020): creates run-scoped topics and an effects table, drives the order processor through a
 * baseline and a fault phase, judges it from the recorded effects, and always cleans up.
 *
 * <p>Only point it at a sandbox cluster: it creates and deletes topics. The caller enforces that (ADR-0019).
 */
public final class LabRunner {
    private static final int BASELINE_RATE = 100;

    private LabRunner() {}

    /**
     * @throws IllegalArgumentException if the configuration is invalid or above its limits
     * @throws LabException.Unavailable if the experiment needs Toxiproxy and the target has none
     * @throws LabException.Cancelled   if the token was cancelled (after cleanup)
     * @throws LabException             for infrastructure failures (after cleanup)
     */
    public static LabReport run(LabRunRequest request, Target target, ProgressListener progress,
            CancellationToken cancel) {
        RunConfig cfg = ExperimentCatalog.resolve(request.experiment(), request.config());
        if (request.experiment() == ExperimentId.DEPENDENCY_FAILURE && target.toxiproxy() == null) {
            throw new LabException.Unavailable("The dependency_failure experiment needs Toxiproxy between the consumer "
                    + "and its dependency, and no Toxiproxy API URL is configured. Start one (docker compose "
                    + "--profile lab up -d toxiproxy) and pass --toxiproxy http://127.0.0.1:8474.");
        }
        return new Run(request, target, cfg, progress == null ? ProgressListener.NONE : progress,
                cancel == null ? CancellationToken.NONE : cancel).execute();
    }

    private record Settle(long settledAfterMs, boolean stalled, Long lagRecoveryMs, long lagAtEnd, boolean complete) {}

    /** Not private so a test can drive {@link #execute()} with fake steps (no Docker). */
    static class Run {
        final LabRunRequest req;
        final Target target;
        final RunConfig cfg;
        final ProgressListener progress;
        final CancellationToken cancel;
        final Experiment experiment;
        final String id;
        final String orders;
        final String dlq;
        final String group;
        final long deadlineNanos;
        final boolean useProxy;
        final List<OrderProcessor> suts = new ArrayList<>();

        Admin admin;
        KafkaProducer<byte[], byte[]> producer;
        EffectsStore store;
        KafkaOps.DlqReader dlqReader;
        PricingService pricing;
        ToxiproxyClient toxi;
        OrderProcessor sut;
        boolean topicsCreated;
        boolean tableCreated;
        boolean proxyCreated;
        volatile String limitHit;
        String toxiVersion;

        Run(LabRunRequest req, Target target, RunConfig cfg, ProgressListener progress, CancellationToken cancel) {
            this.req = req;
            this.target = target;
            this.cfg = cfg;
            this.progress = progress;
            this.cancel = cancel;
            this.experiment = ExperimentCatalog.get(req.experiment());
            this.id = req.experiment().id();
            this.orders = RunIds.ordersTopic(req.runId());
            this.dlq = RunIds.dlqTopic(req.runId());
            this.group = RunIds.groupId(req.runId());
            this.deadlineNanos = System.nanoTime() + cfg.longValue("maxDurationSeconds") * 1_000_000_000L;
            this.useProxy = req.experiment() == ExperimentId.DEPENDENCY_FAILURE;
        }

        LabReport execute() {
            Map<String, Object> baseline = new LinkedHashMap<>();
            Map<String, Object> fault = new LinkedHashMap<>();
            List<InvariantResult> results = new ArrayList<>();
            Map<String, Object> env = Map.of();
            RuntimeException failure = null;
            String cleanup;
            try {
                env = setup();
                baseline = runBaseline();
                results = runFault(fault);
            } catch (RuntimeException e) {
                failure = e;
            } finally {
                // Also runs on an Error (OutOfMemoryError, AssertionError, ...), so topics, table and proxy never leak.
                cleanup = cleanup();
            }
            if (failure != null) {
                throw failure instanceof LabException || failure instanceof IllegalArgumentException ? failure
                        : new LabException("Run failed: " + failure, failure);
            }
            Map<String, Object> reported = new LinkedHashMap<>(cfg.asMap());
            reported.put("experiment", id);
            reported.put("runId", req.runId().toString());
            reported.put("sampleBugs", req.bugs().stream().map(SampleBug::id).sorted().toList());
            String limit = limitHit;
            if (limit != null) {
                results = results.stream().map(r -> Invariants.inconclusive(r, limit)).toList();
            }
            return new LabReport(env, reported, baseline, fault, results, limit, cleanup);
        }

        // ---- setup ----

        Map<String, Object> setup() {
            say("setup", "Creating topics " + orders + " and " + dlq + ", table " + RunIds.effectsTable(req.runId()));
            admin = Admin.create(KafkaOps.clientProperties(target));
            producer = new KafkaProducer<>(producerProperties());
            store = new EffectsStore(target, RunIds.effectsTable(req.runId()));
            topicsCreated = true; // one of the two may exist already: cleanup tries to delete both
            try {
                KafkaOps.createTopics(admin, cfg.integer("partitions"), orders);
                KafkaOps.createTopics(admin, 1, dlq);
            } catch (Exception e) {
                throw new LabException("Cannot create topics: " + e.getMessage(), e);
            }
            tableCreated = true;
            store.create(!req.bugs().contains(SampleBug.NOT_IDEMPOTENT));
            try {
                pricing = PricingService.start(InetAddress.getByName(useProxy ? "0.0.0.0" : "127.0.0.1"));
            } catch (java.io.IOException e) {
                throw new LabException("Cannot start the pricing service: " + e.getMessage(), e);
            }
            if (useProxy) {
                Target.Toxiproxy t = target.toxiproxy();
                toxi = new ToxiproxyClient(t.apiUrl());
                toxiVersion = toxi.version();
                toxi.createProxy(RunIds.proxyName(req.runId()), "0.0.0.0:" + t.listenPort(),
                        t.upstreamHost() + ":" + pricing.port());
                proxyCreated = true;
            }
            dlqReader = new KafkaOps.DlqReader(target, dlq, 1);
            Map<String, Object> env = EnvironmentInfo.collect(brokerInfo(), store.serverVersion(),
                    toxiVersion == null ? "not used" : toxiVersion);
            sut = newSut();
            sut.start();
            return env;
        }

        OrderProcessor newSut() {
            URI pricingUrl = useProxy
                    ? URI.create("http://" + target.toxiproxy().clientHost() + ":" + target.toxiproxy().clientPort())
                    : URI.create("http://127.0.0.1:" + pricing.port());
            OrderProcessor p = new OrderProcessor(new OrderProcessor.Config(target.bootstrapServers(),
                    target.kafkaProperties(), orders, dlq, group, target.jdbcUrl(), target.jdbcUser(),
                    target.jdbcPassword(), store.table(), pricingUrl, req.bugs(), cfg.integer("maxPollIntervalMs"), 100,
                    4));
            suts.add(p);
            return p;
        }

        String brokerInfo() {
            try {
                int nodes = admin.describeCluster().nodes().get(10, TimeUnit.SECONDS).size();
                String meta = "unknown";
                var fm = admin.describeFeatures().featureMetadata().get(10, TimeUnit.SECONDS);
                var v = fm.finalizedFeatures().get("metadata.version");
                if (v != null) {
                    meta = "level " + v.maxVersionLevel();
                }
                return "brokers=" + nodes + ", metadata.version " + meta;
            } catch (Exception e) {
                return "unknown";
            }
        }

        Properties producerProperties() {
            Properties p = KafkaOps.clientProperties(target);
            p.put("key.serializer", ByteArraySerializer.class.getName());
            p.put("value.serializer", ByteArraySerializer.class.getName());
            p.put("acks", "all");
            p.put("enable.idempotence", "true");
            p.put("max.block.ms", "20000");
            p.put("delivery.timeout.ms", "30000");
            p.put("request.timeout.ms", "15000");
            return p;
        }

        // ---- baseline ----

        Map<String, Object> runBaseline() {
            int n = cfg.integer("baselineEvents");
            say("baseline", "Producing " + n + " events with no fault");
            Expected exp = new Expected();
            EventGenerator gen = new EventGenerator(id, EffectsStore.BASELINE_PREFIX, cfg.integer("keys"),
                    cfg.integer("partitions"), cfg.longValue("seed") + 1, Schedule.constant(n, BASELINE_RATE),
                    EventGenerator.Faults.NONE);
            Sender.Result sent = new Sender(producer, orders, deadlineNanos, cancel).run(gen, exp);
            markDeadline(sent);
            long wanted = exp.validCount();
            long stallMs = Math.max(cfg.longValue("stallSeconds"), 10) * 1000;
            long got = awaitCount(wanted, stallMs);
            List<Effect> effects = store.read(true);
            long[] lat = effects.stream().mapToLong(e -> Math.max(0, e.processedAtMs() - e.producedAtMs())).sorted()
                    .toArray();
            long lastProcessed = effects.stream().mapToLong(Effect::processedAtMs).max()
                    .orElse(System.currentTimeMillis());
            long durationMs = Math.max(1, lastProcessed - sent.startMs());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("eventsSent", wanted);
            m.put("eventsProcessed", got);
            m.put("completed", got >= wanted);
            m.put("durationMs", durationMs);
            m.put("throughputPerSecond", Math.round(got * 1000.0 / durationMs * 10) / 10.0);
            m.put("latencyMsP50", Invariants.percentile(lat, 0.50));
            m.put("latencyMsP99", Invariants.percentile(lat, 0.99));
            say("baseline", got + "/" + wanted + " events processed");
            return m;
        }

        // ---- fault phase ----

        List<InvariantResult> runFault(Map<String, Object> fault) {
            say("fault", "Starting the fault phase of " + id);
            Expected exp = new Expected();
            Settle settle;
            long delayMs = cfg.longValue("processingDelayMs");
            long faultStart = System.currentTimeMillis();
            long outageEndMs = -1;
            long maxBuffered = -1;
            long heapDelta = 0;
            long samples = 0;
            try {
                if (delayMs > 0) {
                    sut.setProcessingDelay(Duration.ofMillis(delayMs));
                }
                switch (req.experiment()) {
                    case CONSUMER_CRASH -> settle = crashScenario(exp, fault);
                    case DEPENDENCY_FAILURE -> {
                        long[] out = new long[1];
                        settle = dependencyScenario(exp, fault, out);
                        outageEndMs = out[0];
                    }
                    case SATURATION -> {
                        long[] out = new long[3];
                        settle = saturationScenario(exp, fault, out);
                        maxBuffered = out[0];
                        heapDelta = out[1];
                        samples = out[2];
                    }
                    default -> {
                        Sender.Result sent = new Sender(producer, orders, deadlineNanos, cancel).run(generator(), exp);
                        markDeadline(sent);
                        fault.put("eventsSent", sent.sent());
                        fault.put("sendErrors", sent.errors());
                        fault.put("produceDurationMs", sent.endMs() - sent.startMs());
                        settle = settle(exp, sent.endMs());
                    }
                }
            } finally {
                sut.setProcessingDelay(Duration.ZERO);
            }
            fault.put("validEvents", exp.validCount());
            fault.put("invalidEvents", exp.invalidKeys().size());
            fault.put("duplicatesProduced", exp.duplicates());
            fault.put("settledAfterMs", settle.settledAfterMs());
            fault.put("stalled", settle.stalled());
            fault.put("lagRecoveryMs", settle.lagRecoveryMs());
            fault.put("processingDelayMs", delayMs);
            fault.put("totalMs", System.currentTimeMillis() - faultStart);
            OrderProcessor.Stats st = sut.stats();
            Map<String, Object> sutMap = new LinkedHashMap<>();
            sutMap.put("processed", st.processed());
            sutMap.put("sentToDlq", st.dlq());
            sutMap.put("rebalances", st.rebalances());
            sutMap.put("alive", st.alive());
            sutMap.put("failure", st.failure());
            fault.put("consumer", sutMap);
            return evaluate(exp, settle, outageEndMs, maxBuffered, heapDelta, samples);
        }

        EventGenerator generator() {
            Schedule schedule = req.experiment() == ExperimentId.BURST
                    ? Schedule.burst(cfg.integer("ratePerSecond"), cfg.integer("burstMultiplier"),
                            cfg.integer("leadSeconds"), cfg.integer("burstSeconds"), cfg.integer("tailSeconds"))
                    : Schedule.constant(cfg.longValue("events"), cfg.integer("ratePerSecond"));
            EventGenerator.Faults faults = switch (req.experiment()) {
                case DUPLICATE -> new EventGenerator.Faults(cfg.decimal("duplicateRatio"), 0, 0, 0, 0, 0);
                case DELAY -> new EventGenerator.Faults(0, cfg.decimal("delayedRatio"), cfg.longValue("delayMs"), 0, 0,
                        0);
                case REORDER -> new EventGenerator.Faults(0, 0, 0, 0, cfg.decimal("splitKeyRatio"),
                        cfg.longValue("reorderDelayMs"));
                case INVALID_SCHEMA -> new EventGenerator.Faults(0, 0, 0, cfg.decimal("invalidRatio"), 0, 0);
                default -> EventGenerator.Faults.NONE;
            };
            return new EventGenerator(id, "", cfg.integer("keys"), cfg.integer("partitions"), cfg.longValue("seed"),
                    schedule, faults);
        }

        /** Kills the consumer mid-batch, then starts a new instance in the same group. */
        Settle crashScenario(Expected exp, Map<String, Object> fault) {
            long processedAtStart = sut.stats().processed();
            ExecutorService ex = Executors.newSingleThreadExecutor();
            try {
                Future<Sender.Result> prod = ex.submit(
                        () -> new Sender(producer, orders, deadlineNanos, cancel).run(generator(), exp));
                long crashAfter = cfg.longValue("crashAfterEvents");
                long give = System.nanoTime() + 30_000_000_000L;
                OrderProcessor.Stats at = sut.stats();
                boolean triggered = false;
                while (System.nanoTime() < give && !cancel.isCancelled()) {
                    at = sut.stats();
                    if (at.processed() - processedAtStart >= crashAfter && at.buffered() > 0
                            && at.processedSinceCommit() > 0) {
                        triggered = true;
                        break;
                    }
                    sleep(2);
                }
                say("fault", "Crashing the consumer after " + (at.processed() - processedAtStart) + " events");
                sut.crash();
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("triggeredMidBatch", triggered);
                c.put("processedAtCrash", at.processed() - processedAtStart);
                c.put("bufferedAtCrash", at.buffered());
                c.put("processedNotCommittedAtCrash", at.processedSinceCommit());
                long restart = System.currentTimeMillis();
                sut = newSut();
                sut.setProcessingDelay(Duration.ofMillis(cfg.longValue("processingDelayMs")));
                sut.start();
                c.put("restartMs", System.currentTimeMillis() - restart);
                fault.put("crash", c);
                Sender.Result sent = get(prod);
                markDeadline(sent);
                fault.put("eventsSent", sent.sent());
                fault.put("sendErrors", sent.errors());
                return settle(exp, sent.endMs());
            } finally {
                ex.shutdownNow();
            }
        }

        /** Latency, then a timeout (connection held, then cut), on the proxy in front of the pricing service. */
        Settle dependencyScenario(Expected exp, Map<String, Object> fault, long[] outageEnd) {
            String proxy = RunIds.proxyName(req.runId());
            ExecutorService ex = Executors.newSingleThreadExecutor();
            long t0 = System.currentTimeMillis();
            try {
                Future<Sender.Result> prod = ex.submit(
                        () -> new Sender(producer, orders, deadlineNanos, cancel).run(generator(), exp));
                long outageMs = cfg.longValue("outageSeconds") * 1000;
                sleepUntil(t0 + cfg.longValue("outageStartSeconds") * 1000);
                long outageStart = System.currentTimeMillis();
                say("fault", "Dependency degraded: latency " + cfg.integer("latencyMs") + " ms, then timeout");
                boolean latency = false;
                boolean timeout = false;
                try {
                    toxi.addToxic(proxy, "lab-latency", "latency",
                            Map.of("latency", cfg.integer("latencyMs"), "jitter", 0));
                    latency = true;
                    sleepUntil(outageStart + outageMs / 3);
                    toxi.removeToxic(proxy, "lab-latency");
                    latency = false;
                    toxi.addToxic(proxy, "lab-timeout", "timeout", Map.of("timeout", 3000));
                    timeout = true;
                    sleepUntil(outageStart + outageMs);
                    toxi.removeToxic(proxy, "lab-timeout");
                    timeout = false;
                } finally {
                    if (latency) {
                        quiet(() -> toxi.removeToxic(proxy, "lab-latency"));
                    }
                    if (timeout) {
                        quiet(() -> toxi.removeToxic(proxy, "lab-timeout"));
                    }
                }
                outageEnd[0] = System.currentTimeMillis();
                say("fault", "Dependency restored");
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("outageStartMs", outageStart - t0);
                o.put("outageMs", outageEnd[0] - outageStart);
                o.put("latencyToxicMs", cfg.integer("latencyMs"));
                o.put("timeoutToxicMs", 3000);
                fault.put("outage", o);
                Sender.Result sent = get(prod);
                markDeadline(sent);
                fault.put("eventsSent", sent.sent());
                fault.put("sendErrors", sent.errors());
                return settle(exp, sent.endMs());
            } finally {
                ex.shutdownNow();
            }
        }

        /** Produces above the processing capacity and samples how many records the consumer holds in memory. */
        Settle saturationScenario(Expected exp, Map<String, Object> fault, long[] out) {
            Runtime rt = Runtime.getRuntime();
            System.gc();
            long heapBefore = rt.totalMemory() - rt.freeMemory();
            long maxUsed = heapBefore;
            long maxBuffered = 0;
            long samples = 0;
            ExecutorService ex = Executors.newSingleThreadExecutor();
            try {
                Future<Sender.Result> prod = ex.submit(
                        () -> new Sender(producer, orders, deadlineNanos, cancel).run(generator(), exp));
                long settleUntil = -1;
                while (true) {
                    maxBuffered = Math.max(maxBuffered, sut.stats().buffered());
                    maxUsed = Math.max(maxUsed, rt.totalMemory() - rt.freeMemory());
                    samples++;
                    if (cancel.isCancelled()) {
                        throw new LabException.Cancelled();
                    }
                    if (prod.isDone() && settleUntil < 0) {
                        settleUntil = System.currentTimeMillis() + cfg.longValue("settleSeconds") * 1000;
                    }
                    if (settleUntil > 0 && System.currentTimeMillis() >= settleUntil) {
                        break;
                    }
                    if (System.nanoTime() > deadlineNanos) {
                        limitHit = "max_duration";
                        break;
                    }
                    sleep(20);
                }
                Sender.Result sent = prod.isDone() ? get(prod)
                        : new Sender.Result(exp.validCount(), 0, 0, System.currentTimeMillis(), true);
                markDeadline(sent);
                fault.put("eventsSent", sent.sent());
                fault.put("sendErrors", sent.errors());
                fault.put("produceDurationMs", sent.endMs() - sent.startMs());
                fault.put("maxBufferedRecords", maxBuffered);
                fault.put("heapUsedBeforeBytes", heapBefore);
                fault.put("heapUsedMaxBytes", maxUsed);
                out[0] = maxBuffered;
                out[1] = maxUsed - heapBefore;
                out[2] = samples;
                return new Settle(0, false, null, 0, false);
            } finally {
                ex.shutdownNow();
            }
        }

        // ---- settling ----

        /** Waits until every produced event has an effect (and every invalid one a DLQ record), or progress stops. */
        Settle settle(Expected exp, long productionEndMs) {
            boolean needLag = experiment.invariants().contains(Invariant.LAG_RECOVERS.id());
            long wantValid = exp.validCount();
            var invalid = exp.invalidKeys();
            long start = System.currentTimeMillis();
            long stallMs = cfg.longValue("stallSeconds") * 1000;
            long recoveryMs = cfg.has("recoverySeconds") ? cfg.longValue("recoverySeconds") * 1000 : Long.MAX_VALUE;
            long lastChange = start;
            long lastE = -1;
            long lastD = -1;
            long lastLag = Long.MIN_VALUE;
            Long lagZeroAt = null;
            boolean stalled = false;
            boolean complete = false;
            long lag = 0;
            while (true) {
                if (cancel.isCancelled()) {
                    throw new LabException.Cancelled();
                }
                long now = System.currentTimeMillis();
                long e = store.countDistinct(false);
                var seen = dlqReader.keys();
                long d = invalid.stream().filter(seen::contains).count();
                lag = needLag ? KafkaOps.lag(admin, orders, group) : 0;
                if (needLag && lag == 0 && lagZeroAt == null) {
                    lagZeroAt = now;
                }
                if (e != lastE || d != lastD || lag != lastLag) {
                    lastChange = now;
                    lastE = e;
                    lastD = d;
                    lastLag = lag;
                }
                if (e >= wantValid && d >= invalid.size() && (!needLag || lag == 0)) {
                    complete = true;
                    break;
                }
                if (now - lastChange > stallMs) {
                    stalled = true;
                    break;
                }
                if (needLag && now - productionEndMs > recoveryMs) {
                    break;
                }
                if (System.nanoTime() > deadlineNanos) {
                    limitHit = "max_duration";
                    break;
                }
                sleep(150);
            }
            Long recovery = lagZeroAt == null ? null : Math.max(0, lagZeroAt - productionEndMs);
            say("settle", (complete ? "complete" : stalled ? "stalled" : "stopped") + ", lag " + lag);
            return new Settle(System.currentTimeMillis() - start, stalled, recovery, lag, complete);
        }

        long awaitCount(long wanted, long stallMs) {
            long last = -1;
            long lastChange = System.currentTimeMillis();
            while (true) {
                if (cancel.isCancelled()) {
                    throw new LabException.Cancelled();
                }
                long n = store.countDistinct(true);
                if (n >= wanted) {
                    return n;
                }
                long now = System.currentTimeMillis();
                if (n != last) {
                    last = n;
                    lastChange = now;
                }
                if (System.nanoTime() > deadlineNanos) {
                    limitHit = "max_duration";
                    return n;
                }
                if (now - lastChange > stallMs) {
                    return n;
                }
                sleep(100);
            }
        }

        // ---- judging ----

        List<InvariantResult> evaluate(Expected exp, Settle settle, long outageEndMs, long maxBuffered, long heapDelta,
                long samples) {
            List<Effect> effects = store.read(false);
            List<InvariantResult> out = new ArrayList<>();
            for (String name : experiment.invariants()) {
                Invariant inv = Arrays.stream(Invariant.values()).filter(i -> i.id().equals(name)).findFirst()
                        .orElseThrow();
                out.add(switch (inv) {
                    case NO_LOSS -> Invariants.noLoss(id, exp.validPerKey(), effects);
                    case NO_DUPLICATES -> Invariants.noDuplicates(effects);
                    case PER_KEY_ORDER -> Invariants.perKeyOrder(effects);
                    case INVALID_TO_DLQ -> Invariants.invalidToDlq(exp.invalidKeys(), dlqReader.keys(), effects);
                    case BOUNDED_LATENCY ->
                        Invariants.boundedLatency(exp.validPerKey(), effects, cfg.longValue("latencyThresholdMs"));
                    case LAG_RECOVERS -> Invariants.lagRecovers(settle.lagRecoveryMs(),
                            cfg.longValue("recoverySeconds") * 1000, settle.lagAtEnd());
                    case BOUNDED_MEMORY -> Invariants.boundedMemory(maxBuffered, cfg.longValue("maxBufferedRecords"),
                            heapDelta, samples);
                    case PROGRESS_AFTER_OUTAGE ->
                        Invariants.progressAfterOutage(effects, outageEndMs, cfg.longValue("progressSeconds") * 1000);
                });
            }
            return out;
        }

        // ---- cleanup ----

        String cleanup() {
            int total = 0;
            int failed = 0;
            say("cleanup", "Stopping the consumer and deleting the run's topics and table");
            for (OrderProcessor p : suts) {
                total++;
                try {
                    p.stop();
                } catch (RuntimeException e) {
                    try {
                        p.crash();
                    } catch (RuntimeException e2) {
                        failed++;
                    }
                }
            }
            if (dlqReader != null) {
                quiet(dlqReader::close);
            }
            if (pricing != null) {
                quiet(pricing::close);
            }
            if (proxyCreated) {
                total++;
                try {
                    toxi.deleteProxy(RunIds.proxyName(req.runId()));
                } catch (RuntimeException e) {
                    failed++;
                }
            }
            if (tableCreated) {
                total++;
                try {
                    store.drop();
                } catch (RuntimeException e) {
                    failed++;
                }
            }
            if (topicsCreated && admin != null) {
                total++;
                quiet(() -> admin.deleteConsumerGroups(List.of(group)).all().get(10, TimeUnit.SECONDS));
                try {
                    KafkaOps.deleteTopics(admin, List.of(orders, dlq));
                } catch (Exception e) {
                    failed++;
                }
            }
            if (producer != null) {
                quiet(() -> producer.close(Duration.ofSeconds(2)));
            }
            if (store != null) {
                quiet(store::close);
            }
            if (admin != null) {
                quiet(() -> admin.close(Duration.ofSeconds(5)));
            }
            return failed == 0 ? "done" : failed >= total ? "failed" : "partial";
        }

        // ---- small helpers ----

        void markDeadline(Sender.Result r) {
            if (r.stoppedByDeadline()) {
                limitHit = "max_duration";
            }
        }

        void say(String phase, String message) {
            progress.onProgress(phase, message);
        }

        void sleep(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new LabException.Cancelled();
            }
        }

        void sleepUntil(long wallMs) {
            while (System.currentTimeMillis() < wallMs) {
                if (cancel.isCancelled()) {
                    throw new LabException.Cancelled();
                }
                sleep(Math.min(50, Math.max(1, wallMs - System.currentTimeMillis())));
            }
        }

        <T> T get(Future<T> f) {
            try {
                return f.get();
            } catch (java.util.concurrent.ExecutionException e) {
                if (e.getCause() instanceof RuntimeException re) {
                    throw re;
                }
                throw new LabException("Producer failed: " + e.getCause(), e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new LabException.Cancelled();
            }
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void quiet(ThrowingRunnable r) {
        try {
            r.run();
        } catch (Exception ignored) {
            // best effort
        }
    }
}
