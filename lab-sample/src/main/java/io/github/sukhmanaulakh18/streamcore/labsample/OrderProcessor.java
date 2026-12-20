package io.github.sukhmanaulakh18.streamcore.labsample;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.consumer.CloseOptions;
import org.apache.kafka.clients.consumer.CommitFailedException;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The "order processor": the system under test of the reliability lab (ADR-0020). It reads orders, validates them,
 * asks the pricing service for a price, writes one effect row per order to PostgreSQL and commits offsets after the
 * work is done. With no bugs it is correct; each {@link SampleBug} swaps in one deliberate defect.
 *
 * <p>Correct design: a poll thread keeps polling (so it never exceeds {@code max.poll.interval.ms}) and hands each
 * poll result, as one batch, to a bounded queue; when the queue is full it pauses the partitions. One worker thread
 * processes batches in order, so per-partition order is preserved. Offsets of fully processed batches are committed
 * synchronously by the poll thread. Invalid records go to the DLQ; a dependency that keeps failing (5 attempts, 2 s
 * timeout, exponential backoff) sends the record to the DLQ too. The effect insert is idempotent.
 *
 * <p>The processor runs in-process so the lab can pause, slow or kill it. See {@link #crash()} for how faithful the
 * simulated kill is.
 */
public final class OrderProcessor implements AutoCloseable {

    /** Configuration. {@code kafkaProperties} are client properties (security, etc.) applied to every Kafka client. */
    public record Config(String bootstrapServers, Map<String, String> kafkaProperties, String inputTopic,
            String dlqTopic, String groupId, String jdbcUrl, String jdbcUser, String jdbcPassword,
            String effectsTable, URI pricingUrl, Set<SampleBug> bugs, int maxPollIntervalMs, int maxPollRecords,
            int queueCapacityBatches) {

        public Config {
            if (!effectsTable.matches("[a-z][a-z0-9_]{0,62}")) {
                throw new IllegalArgumentException("Invalid effects table name");
            }
            kafkaProperties = Map.copyOf(kafkaProperties);
            bugs = bugs.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(bugs));
        }

        public static Config of(String bootstrapServers, String inputTopic, String dlqTopic, String groupId,
                String jdbcUrl, String jdbcUser, String jdbcPassword, String effectsTable, URI pricingUrl,
                Set<SampleBug> bugs) {
            return new Config(bootstrapServers, Map.of(), inputTopic, dlqTopic, groupId, jdbcUrl, jdbcUser,
                    jdbcPassword, effectsTable, pricingUrl, bugs, 30_000, 100, 4);
        }
    }

    /** A snapshot of the counters. {@code buffered} is the number of records held in memory, queued or in flight. */
    public record Stats(long buffered, long processed, long processedSinceCommit, long dlq, long rebalances,
            boolean alive, String failure) {}

    private static final int MAX_ATTEMPTS = 5;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration INITIAL_BACKOFF = Duration.ofMillis(100);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private record Batch(List<ConsumerRecord<byte[], byte[]>> records) {}

    private final Config config;
    private final BlockingQueue<Batch> queue;
    private final Map<TopicPartition, Long> completed = new HashMap<>();
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<Connection> connection = new ThreadLocal<>();
    private final AtomicLong buffered = new AtomicLong();
    private final AtomicLong processed = new AtomicLong();
    private final AtomicLong dlqCount = new AtomicLong();
    private final AtomicLong rebalances = new AtomicLong();
    private volatile long processedAtCommit;
    private volatile Duration processingDelay = Duration.ZERO;
    private volatile boolean userPaused;
    private volatile boolean running;
    private volatile boolean crashed;
    private volatile boolean started;
    private volatile Throwable failure;
    private volatile Batch current;
    private final CountDownLatch assigned = new CountDownLatch(1);

    private KafkaConsumer<byte[], byte[]> consumer;
    private KafkaProducer<byte[], byte[]> producer;
    private HttpClient http;
    private ExecutorService pool;
    private Thread pollThread;
    private Thread workerThread;

    public OrderProcessor(Config config) {
        this.config = config;
        this.queue = config.bugs().contains(SampleBug.UNBOUNDED_BUFFER)
                ? new LinkedBlockingQueue<>()
                : new ArrayBlockingQueue<>(config.queueCapacityBatches());
    }

    private boolean bug(SampleBug b) {
        return config.bugs().contains(b);
    }

    /** Starts the processor and returns once the consumer has been assigned partitions (or fails after 30 s). */
    public synchronized void start() {
        if (started) {
            throw new IllegalStateException("already started");
        }
        started = true;
        running = true;
        consumer = new KafkaConsumer<>(consumerProperties());
        producer = new KafkaProducer<>(producerProperties());
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        if (bug(SampleBug.PARALLEL_BREAKS_ORDER)) {
            pool = Executors.newFixedThreadPool(8);
        }
        pollThread = new Thread(this::pollLoop, "order-processor-poll");
        pollThread.setDaemon(true);
        if (!bug(SampleBug.SLOW_POLL_LOOP)) {
            workerThread = new Thread(this::workerLoop, "order-processor-worker");
            workerThread.setDaemon(true);
            workerThread.start();
        }
        pollThread.start();
        try {
            if (!assigned.await(30, TimeUnit.SECONDS)) {
                crash();
                throw new IllegalStateException("No partitions assigned within 30 s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    public void pause() {
        userPaused = true;
    }

    public void resume() {
        userPaused = false;
    }

    /** Extra time spent on every record, to simulate slow processing. Takes effect for the next record. */
    public void setProcessingDelay(Duration delay) {
        this.processingDelay = delay;
    }

    public Stats stats() {
        return new Stats(buffered.get(), processed.get(), processed.get() - processedAtCommit, dlqCount.get(),
                rebalances.get(), running, failure == null ? null : failure.toString());
    }

    /**
     * Simulates a killed process: threads are interrupted, no offsets are committed, in-flight work and buffered
     * records are dropped, JDBC connections and the HTTP client are torn down without waiting.
     *
     * <p>Fidelity: this is a thread-level kill, not a process kill. A killed process leaves its group membership to
     * expire after {@code session.timeout.ms}; here the consumer is closed with a zero timeout, which does send a
     * LeaveGroup request (the Kafka client cannot be dropped without its heartbeat thread keeping the member alive
     * until {@code max.poll.interval.ms}). So the group rebalances quickly instead of after the session timeout.
     * Everything else matches a kill: nothing is committed, nothing is drained, a batch half done stays half done.
     */
    public void crash() {
        crashed = true;
        running = false;
        if (consumer != null) {
            consumer.wakeup();
        }
        if (workerThread != null) {
            workerThread.interrupt();
        }
        if (pool != null) {
            pool.shutdownNow();
        }
        if (http != null) {
            http.shutdownNow();
        }
        join(pollThread, 5_000);
        join(workerThread, 2_000);
        closeConnections();
        if (producer != null) {
            producer.close(Duration.ZERO);
        }
    }

    /** Graceful stop: stops polling, closes the consumer (committing nothing beyond completed batches). */
    public void stop() {
        if (!started || crashed) {
            return;
        }
        running = false;
        if (consumer != null) {
            consumer.wakeup();
        }
        join(pollThread, 10_000);
        if (workerThread != null) {
            workerThread.interrupt();
        }
        join(workerThread, 5_000);
        if (pool != null) {
            pool.shutdownNow();
        }
        if (http != null) {
            http.shutdownNow();
        }
        closeConnections();
        if (producer != null) {
            producer.close(Duration.ofSeconds(2));
        }
    }

    @Override
    public void close() {
        stop();
    }

    // ---- poll thread ----

    private void pollLoop() {
        boolean pausedByUs = false;
        try {
            consumer.subscribe(List.of(config.inputTopic()), new ConsumerRebalanceListener() {
                @Override
                public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                    rebalances.incrementAndGet();
                    if (!crashed && !bug(SampleBug.SLOW_POLL_LOOP)) {
                        waitWorkerIdle(5_000);
                        dropQueued();
                        commitCompleted();
                    }
                }

                @Override
                public void onPartitionsLost(Collection<TopicPartition> partitions) {
                    rebalances.incrementAndGet();
                    dropQueued();
                }

                @Override
                public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                    assigned.countDown();
                }
            });
            while (running) {
                boolean wantPause = userPaused
                        || (!bug(SampleBug.UNBOUNDED_BUFFER) && !bug(SampleBug.SLOW_POLL_LOOP)
                                && queue.size() >= config.queueCapacityBatches())
                        || (pausedByUs && !bug(SampleBug.UNBOUNDED_BUFFER) && queue.size() > config.queueCapacityBatches() / 2);
                if (wantPause) {
                    consumer.pause(consumer.assignment());
                } else {
                    consumer.resume(consumer.paused());
                }
                pausedByUs = wantPause;
                ConsumerRecords<byte[], byte[]> polled = consumer.poll(Duration.ofMillis(100));
                if (!polled.isEmpty()) {
                    if (bug(SampleBug.SLOW_POLL_LOOP)) {
                        processInline(polled);
                    } else {
                        if (bug(SampleBug.COMMIT_BEFORE_PROCESS)) {
                            consumer.commitSync();
                        }
                        List<ConsumerRecord<byte[], byte[]>> list = new ArrayList<>(polled.count());
                        polled.forEach(list::add);
                        buffered.addAndGet(list.size());
                        queue.put(new Batch(list));
                    }
                }
                if (!bug(SampleBug.COMMIT_BEFORE_PROCESS) && !bug(SampleBug.SLOW_POLL_LOOP)) {
                    commitCompleted();
                }
            }
        } catch (WakeupException e) {
            // stop() or crash()
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            if (!crashed) {
                fail(t);
            }
        } finally {
            try {
                if (crashed) {
                    consumer.close(CloseOptions.timeout(Duration.ZERO));
                } else {
                    consumer.close(CloseOptions.timeout(Duration.ofSeconds(5)));
                }
            } catch (RuntimeException ignored) {
                // closing a consumer that is already broken
            }
        }
    }

    /** The slow_poll_loop bug: the dependency is called inside the poll loop, with no pause. */
    private void processInline(ConsumerRecords<byte[], byte[]> polled) throws InterruptedException {
        for (ConsumerRecord<byte[], byte[]> r : polled) {
            if (!running) {
                return;
            }
            processOne(r);
            sleepDelay();
        }
        try {
            consumer.commitSync();
        } catch (CommitFailedException e) {
            // Kicked out of the group because the loop took longer than max.poll.interval.ms: rejoin and
            // reprocess from the last commit, which is the same slow batch again.
            rebalances.incrementAndGet();
        }
    }

    private void commitCompleted() {
        Map<TopicPartition, OffsetAndMetadata> toCommit = new HashMap<>();
        long processedNow = processed.get();
        synchronized (completed) {
            completed.forEach((tp, next) -> toCommit.put(tp, new OffsetAndMetadata(next)));
            completed.clear();
        }
        if (toCommit.isEmpty()) {
            return;
        }
        try {
            consumer.commitSync(toCommit);
            processedAtCommit = processedNow;
        } catch (CommitFailedException e) {
            rebalances.incrementAndGet();
        }
    }

    private void dropQueued() {
        List<Batch> dropped = new ArrayList<>();
        queue.drainTo(dropped);
        for (Batch b : dropped) {
            buffered.addAndGet(-b.records().size());
        }
    }

    private void waitWorkerIdle(long maxMillis) {
        long deadline = System.nanoTime() + maxMillis * 1_000_000;
        while (current != null && System.nanoTime() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // ---- worker thread ----

    private void workerLoop() {
        try {
            while (running) {
                Batch b = queue.poll(100, TimeUnit.MILLISECONDS);
                if (b == null) {
                    continue;
                }
                current = b;
                boolean done;
                try {
                    done = processBatch(b);
                } finally {
                    current = null;
                }
                buffered.addAndGet(-b.records().size());
                if (done) {
                    synchronized (completed) {
                        for (ConsumerRecord<byte[], byte[]> r : b.records()) {
                            completed.merge(new TopicPartition(r.topic(), r.partition()), r.offset() + 1, Math::max);
                        }
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            if (!crashed) {
                fail(t);
            }
        }
    }

    private boolean processBatch(Batch b) throws Exception {
        if (pool != null) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (ConsumerRecord<byte[], byte[]> r : b.records()) {
                tasks.add(() -> {
                    processOne(r);
                    sleepDelay();
                    return null;
                });
            }
            for (var f : pool.invokeAll(tasks)) {
                try {
                    f.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    throw e.getCause() instanceof Exception ex ? ex : e;
                }
            }
            return true;
        }
        for (ConsumerRecord<byte[], byte[]> r : b.records()) {
            if (!running) {
                return false;
            }
            processOne(r);
            sleepDelay();
        }
        return true;
    }

    private void sleepDelay() throws InterruptedException {
        Duration d = processingDelay;
        if (!d.isZero()) {
            Thread.sleep(d);
        }
    }

    // ---- processing of one record ----

    private void processOne(ConsumerRecord<byte[], byte[]> record) throws InterruptedException {
        OrderEvent event;
        try {
            if (record.value() == null) {
                throw new OrderEvent.InvalidEventException("null_payload");
            }
            event = OrderEvent.parse(record.value());
        } catch (OrderEvent.InvalidEventException e) {
            if (bug(SampleBug.CRASH_ON_INVALID)) {
                throw new IllegalStateException("Invalid payload at " + source(record) + ": " + e.getMessage(), e);
            }
            sendToDlq(record, e.getMessage());
            processed.incrementAndGet();
            return;
        }
        double price;
        try {
            price = price(event);
        } catch (IOException e) {
            if (bug(SampleBug.NO_DEPENDENCY_TIMEOUT)) {
                // No retry: the record is dropped. This is the seeded bug.
                processed.incrementAndGet();
                return;
            }
            sendToDlq(record, "dependency_unavailable");
            processed.incrementAndGet();
            return;
        }
        try {
            insert(event, record, price);
        } catch (SQLException e) {
            throw new IllegalStateException("Effect insert failed: " + e.getMessage(), e);
        }
        processed.incrementAndGet();
    }

    private double price(OrderEvent event) throws IOException, InterruptedException {
        URI uri = URI.create(config.pricingUrl() + "/price?key=" + URLEncoder.encode(event.key(), StandardCharsets.UTF_8)
                + "&seq=" + event.seq());
        if (bug(SampleBug.NO_DEPENDENCY_TIMEOUT)) {
            return parsePrice(call(HttpRequest.newBuilder(uri).GET().build()));
        }
        IOException last = null;
        long backoffMs = INITIAL_BACKOFF.toMillis();
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return parsePrice(call(HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT).GET().build()));
            } catch (IOException e) {
                last = e;
            }
            if (attempt < MAX_ATTEMPTS) {
                Thread.sleep(backoffMs);
                backoffMs *= 2;
            }
        }
        throw last;
    }

    private String call(HttpRequest request) throws IOException, InterruptedException {
        HttpResponse<String> r = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            throw new IOException("pricing answered " + r.statusCode());
        }
        return r.body();
    }

    private static double parsePrice(String body) throws IOException {
        try {
            return JSON.readTree(body).get("price").asDouble();
        } catch (RuntimeException e) {
            throw new IOException("bad pricing response");
        }
    }

    private void insert(OrderEvent e, ConsumerRecord<byte[], byte[]> r, double price) throws SQLException {
        String sql = "insert into " + config.effectsTable()
                + " (experiment_id, event_key, seq, checksum, kafka_partition, kafka_offset, price, produced_at_ms,"
                + " processed_at_ms) values (?,?,?,?,?,?,?,?,?)"
                + (bug(SampleBug.NOT_IDEMPOTENT) ? "" : " on conflict (experiment_id, event_key, seq) do nothing");
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, e.experimentId());
            ps.setString(2, e.key());
            ps.setLong(3, e.seq());
            ps.setString(4, e.checksum());
            ps.setInt(5, r.partition());
            ps.setLong(6, r.offset());
            ps.setDouble(7, price);
            ps.setLong(8, e.producedAtMs());
            ps.setLong(9, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private Connection connection() throws SQLException {
        Connection c = connection.get();
        if (c == null || c.isClosed()) {
            Properties p = new Properties();
            p.setProperty("user", config.jdbcUser());
            p.setProperty("password", config.jdbcPassword());
            c = DriverManager.getConnection(config.jdbcUrl(), p);
            connections.add(c);
            connection.set(c);
        }
        return c;
    }

    private void closeConnections() {
        for (Connection c : connections) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        connections.clear();
    }

    private void sendToDlq(ConsumerRecord<byte[], byte[]> record, String reason) throws InterruptedException {
        ProducerRecord<byte[], byte[]> out = new ProducerRecord<>(config.dlqTopic(), null, record.key(), record.value());
        out.headers().add(new RecordHeader("streamcore-dlq-reason", reason.getBytes(StandardCharsets.UTF_8)));
        out.headers().add(new RecordHeader("streamcore-dlq-source", source(record).getBytes(StandardCharsets.UTF_8)));
        try {
            producer.send(out).get(15, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException("DLQ write failed", e);
        }
        dlqCount.incrementAndGet();
    }

    private static String source(ConsumerRecord<?, ?> r) {
        return r.topic() + "/" + r.partition() + "/" + r.offset();
    }

    private void fail(Throwable t) {
        if (failure == null) {
            failure = t;
        }
        running = false;
        if (consumer != null) {
            consumer.wakeup();
        }
    }

    private static void join(Thread t, long millis) {
        if (t != null) {
            try {
                t.join(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ---- client properties ----

    private Properties consumerProperties() {
        Properties p = new Properties();
        p.putAll(config.kafkaProperties());
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, config.bootstrapServers());
        p.put(ConsumerConfig.GROUP_ID_CONFIG, config.groupId());
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, String.valueOf(config.maxPollRecords()));
        p.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, String.valueOf(config.maxPollIntervalMs()));
        p.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, "6000");
        p.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, "2000");
        p.put(ConsumerConfig.GROUP_PROTOCOL_CONFIG, "classic");
        return p;
    }

    private Properties producerProperties() {
        Properties p = new Properties();
        p.putAll(config.kafkaProperties());
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, config.bootstrapServers());
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        p.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, "10000");
        p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "20000");
        p.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "10000");
        return p;
    }
}
