package io.github.sukhmanaulakh18.streamcore.controlplane.stream;

import java.util.UUID;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.ConsumerGroupService;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.ClusterConnection;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaGateway;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ProblemAdvice;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.common.KafkaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

/** Live lag and throughput over SSE. One Admin client per stream; a shared scheduler drives all streams. */
@Service
public class StreamService {

    private static final Logger log = LoggerFactory.getLogger(StreamService.class);

    private final ClusterService clusters;
    private final KafkaGateway gateway;
    private final ScheduledExecutorService scheduler;
    private final JsonMapper json;
    private final Semaphore permits;
    private final int maxPerWorkspace;
    private final Map<UUID, Semaphore> workspacePermits = new ConcurrentHashMap<>();
    private final int keepAliveSeconds;
    private final long timeoutMillis;

    public StreamService(
            ClusterService clusters, KafkaGateway gateway, ScheduledExecutorService streamScheduler, JsonMapper json,
            StreamcoreProperties properties) {
        this.clusters = clusters;
        this.gateway = gateway;
        this.scheduler = streamScheduler;
        this.json = json;
        this.permits = new Semaphore(properties.stream().maxStreams());
        this.maxPerWorkspace = properties.stream().maxStreamsPerWorkspace();
        this.keepAliveSeconds = properties.stream().keepAliveSeconds();
        this.timeoutMillis = TimeUnit.SECONDS.toMillis(properties.stream().timeoutSeconds());
    }

    public SseEmitter open(UUID ws, String clusterId, Integer intervalParam) {
        return open(ws, clusterId, intervalParam, () -> true);
    }

    /** {@code stillAllowed} is asked before every sample; once it says no, the stream ends. */
    public SseEmitter open(UUID ws, String clusterId, Integer intervalParam, BooleanSupplier stillAllowed) {
        int interval = intervalParam == null ? 2 : intervalParam;
        if (interval < 1 || interval > 60) {
            throw ApiException.validation("intervalSeconds", "Must be between 1 and 60.");
        }
        ClusterConnection connection = clusters.connection(ws, clusterId);
        // The workspace's own cap first, so one workspace cannot take every global slot.
        Semaphore mine = workspacePermits.computeIfAbsent(ws, k -> new Semaphore(maxPerWorkspace));
        if (!mine.tryAcquire()) {
            throw ApiException.unavailable("Too many open streams for this workspace.");
        }
        if (!permits.tryAcquire()) {
            mine.release();
            throw ApiException.unavailable("Too many open streams.");
        }
        Stream stream;
        try {
            stream = new Stream(gateway.open(connection), interval, mine, stillAllowed);
        } catch (RuntimeException e) {
            permits.release();
            mine.release();
            throw e;
        }
        stream.start();
        return stream.emitter;
    }

    private final class Stream {
        private final KafkaSession session;
        private final int interval;
        private final Semaphore workspacePermit;
        private final SseEmitter emitter = new SseEmitter(timeoutMillis);
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Map<String, Long> previousSums = new HashMap<>();
        private long previousNanos;
        private boolean first = true;
        private volatile ScheduledFuture<?> sampler;
        private volatile ScheduledFuture<?> keepAlive;

        private final BooleanSupplier stillAllowed;

        Stream(KafkaSession session, int interval, Semaphore workspacePermit, BooleanSupplier stillAllowed) {
            this.stillAllowed = stillAllowed;
            this.session = session;
            this.interval = interval;
            this.workspacePermit = workspacePermit;
        }

        void start() {
            emitter.onCompletion(this::cleanup);
            emitter.onTimeout(this::cleanup);
            emitter.onError(e -> cleanup());
            sampler = scheduler.scheduleWithFixedDelay(this::sample, 0, interval, TimeUnit.SECONDS);
            keepAlive = scheduler.scheduleWithFixedDelay(
                    this::ping, keepAliveSeconds, keepAliveSeconds, TimeUnit.SECONDS);
            if (closed.get()) {
                cleanup();
            }
        }

        private void sample() {
            if (closed.get()) {
                return;
            }
            try {
                if (!stillAllowed.getAsBoolean()) {
                    cleanup();
                    emitter.complete();
                    return;
                }
                Map<String, Object> body = collect();
                send("sample", json.writeValueAsString(body));
            } catch (KafkaException e) {
                log.warn("Stream sample failed: {}", e.getClass().getSimpleName());
                Map<String, Object> problem = new LinkedHashMap<>();
                problem.put("type", "https://streamcore.dev/problems/kafka-unavailable");
                problem.put("title", "Kafka unavailable");
                problem.put("status", 502);
                problem.put("detail", ProblemAdvice.kafkaDetail(e));
                send("error", json.writeValueAsString(problem));
            } catch (RuntimeException e) {
                log.error("Stream sample crashed", e);
                cleanup();
                emitter.complete();
            }
        }

        private Map<String, Object> collect() {
            List<String> groupIds = session.listConsumerGroupIds();
            Map<String, Long> lags = ConsumerGroupService.totalLags(session, groupIds);
            List<String> topicNames = session.listTopicNames().stream().filter(n -> !n.startsWith("__")).toList();
            List<TopicMetadata> topics = session.describeTopics(topicNames);
            long now = System.nanoTime();
            double elapsedSeconds = (now - previousNanos) / 1e9;

            List<Map<String, Object>> groupItems = new ArrayList<>();
            for (String id : groupIds) {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("groupId", id);
                g.put("totalLag", lags.getOrDefault(id, 0L));
                groupItems.add(g);
            }
            List<Map<String, Object>> topicItems = new ArrayList<>();
            Map<String, Long> sums = new HashMap<>();
            for (TopicMetadata t : topics) {
                long sum = t.endOffsetSum();
                sums.put(t.name(), sum);
                Double rate = null;
                Long before = previousSums.get(t.name());
                if (!first && before != null && elapsedSeconds > 0) {
                    rate = (sum - before) / elapsedSeconds;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", t.name());
                item.put("endOffsetSum", sum);
                item.put("recordsPerSecond", rate);
                topicItems.add(item);
            }
            previousSums.clear();
            previousSums.putAll(sums);
            previousNanos = now;
            first = false;

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("at", Instant.now().toString());
            body.put("groups", groupItems);
            body.put("topics", topicItems);
            return body;
        }

        private void ping() {
            if (closed.get()) {
                return;
            }
            synchronized (emitter) {
                try {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                } catch (IOException | IllegalStateException e) {
                    cleanup();
                }
            }
        }

        private void send(String name, String data) {
            synchronized (emitter) {
                if (closed.get()) {
                    return;
                }
                try {
                    emitter.send(SseEmitter.event().name(name).data(data));
                } catch (IOException | IllegalStateException e) {
                    cleanup();
                }
            }
        }

        private void cleanup() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            ScheduledFuture<?> s = sampler;
            ScheduledFuture<?> k = keepAlive;
            if (s != null) {
                s.cancel(false);
            }
            if (k != null) {
                k.cancel(false);
            }
            try {
                session.close();
            } catch (RuntimeException e) {
                log.warn("Closing stream session failed: {}", e.getClass().getSimpleName());
            } finally {
                permits.release();
                workspacePermit.release();
            }
        }
    }
}
