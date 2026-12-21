package io.github.sukhmanaulakh18.streamcore.engine.broker;

import io.github.sukhmanaulakh18.streamcore.engine.log.CorruptLogException;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import io.github.sukhmanaulakh18.streamcore.engine.log.RecordFormat;
import io.github.sukhmanaulakh18.streamcore.engine.log.RecordTooLargeException;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Topics made of independent partition logs. Offsets and ordering are per partition only.
 *
 * <pre>
 * &lt;dataDir&gt;/topics/&lt;topic&gt;/topic.properties   format.version=1, partitions=N, optional local=i,j (creation commit point)
 * &lt;dataDir&gt;/topics/&lt;topic&gt;/p-&lt;n&gt;/            one Log directory per hosted partition
 * </pre>
 */
public final class Broker implements Closeable {
    private static final String PROPS = "topic.properties";

    /** Cluster mode: a node hosts logs only for the partitions it replicates; the others stay null. */
    private static final class Topic {
        final String name;
        final Log[] partitions;
        final PartitionWriter[] writers;
        final Partitioner partitioner = new Partitioner();

        Topic(String name, Log[] partitions, PartitionWriter[] writers) {
            this.name = name;
            this.partitions = partitions;
            this.writers = writers;
        }
    }

    private final Path topicsDir;
    private final BrokerConfig config;
    private OffsetStore offsets;
    private final Map<String, Topic> topics = new ConcurrentHashMap<>();
    private volatile boolean closed;
    /** Test seam: wraps each partition's appender, e.g. to stall or fail writes. Set before creating topics. */
    private volatile java.util.function.UnaryOperator<PartitionWriter.Appender> appenderDecorator = a -> a;

    private Broker(Path topicsDir, BrokerConfig config) {
        this.topicsDir = topicsDir;
        this.config = config;
    }

    public static Broker open(Path dataDir, BrokerConfig config) throws IOException {
        Path topicsDir = dataDir.resolve("topics");
        Files.createDirectories(topicsDir);
        Broker broker = new Broker(topicsDir, config);
        broker.offsets = OffsetStore.open(dataDir.resolve("offsets"));
        try (Stream<Path> dirs = Files.list(topicsDir)) {
            for (Path dir : dirs.filter(Files::isDirectory).sorted().toList()) {
                Path props = dir.resolve(PROPS);
                // No topic.properties means creation never committed; leave it alone.
                if (!Files.exists(props)) continue;
                String name = dir.getFileName().toString();
                broker.topics.put(name, broker.loadTopic(name, dir, props));
            }
        } catch (IOException | RuntimeException e) {
            try {
                broker.close();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        return broker;
    }

    private Topic loadTopic(String name, Path dir, Path props) throws IOException {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(props)) {
            p.load(in);
        }
        if (!"1".equals(p.getProperty("format.version"))) {
            throw new CorruptLogException("topic " + name + ": unknown format.version " + p.getProperty("format.version"));
        }
        int n;
        try {
            n = Integer.parseInt(p.getProperty("partitions", "").trim());
        } catch (NumberFormatException e) {
            throw new CorruptLogException("topic " + name + ": invalid partitions value", e);
        }
        if (n < 1) throw new CorruptLogException("topic " + name + ": invalid partitions value " + n);
        Set<Integer> local = parseLocal(name, p.getProperty("local"), n);
        Log[] logs = new Log[n];
        try {
            for (int i = 0; i < n; i++) {
                if (local != null && !local.contains(i)) continue;
                Path pd = dir.resolve("p-" + i);
                if (!Files.isDirectory(pd)) {
                    throw new CorruptLogException("topic " + name + ": partition directory p-" + i + " is missing");
                }
                logs[i] = Log.open(pd, config.logConfig());
            }
        } catch (IOException | RuntimeException e) {
            closeAll(logs, e);
            throw e;
        }
        return new Topic(name, logs, createWriters(name, logs));
    }

    private static Set<Integer> parseLocal(String name, String value, int n) {
        if (value == null) return null;
        Set<Integer> out = new TreeSet<>();
        try {
            for (String part : value.split(",")) {
                if (part.isBlank()) continue;
                int i = Integer.parseInt(part.trim());
                if (i < 0 || i >= n) throw new CorruptLogException("topic " + name + ": local partition " + i + " out of range");
                out.add(i);
            }
        } catch (NumberFormatException e) {
            throw new CorruptLogException("topic " + name + ": invalid local value", e);
        }
        return out;
    }

    private PartitionWriter[] createWriters(String topic, Log[] logs) {
        PartitionWriter[] writers = new PartitionWriter[logs.length];
        for (int i = 0; i < logs.length; i++) {
            if (logs[i] == null) continue;
            writers[i] = new PartitionWriter(
                    topic + "-" + i, appenderDecorator.apply(logs[i]::append), config.maxQueuedBytesPerPartition(), config.maxBatchBytes());
        }
        return writers;
    }

    private static void closeAll(Log[] logs, Throwable into) {
        for (Log l : logs) {
            if (l == null) continue;
            try {
                l.close();
            } catch (IOException | RuntimeException x) {
                into.addSuppressed(x);
            }
        }
    }

    public synchronized void createTopic(String name, int partitions) throws IOException {
        createTopic(name, partitions, null);
    }

    /**
     * Creates a topic of {@code partitions} partitions but hosts logs only for {@code local} (null = all).
     * Used in cluster mode, where a node keeps logs only for partitions it replicates.
     */
    public synchronized void createTopic(String name, int partitions, Set<Integer> local) throws IOException {
        ensureOpen();
        if (local != null) {
            for (int i : local) {
                if (i < 0 || i >= partitions) throw new InvalidPartitionException("local partition " + i + " out of range");
            }
        }
        Names.validateTopic(name);
        if (partitions < 1 || partitions > config.maxPartitionsPerTopic()) {
            throw new InvalidPartitionException(
                    "partitions must be in [1, " + config.maxPartitionsPerTopic() + "] but was " + partitions);
        }
        if (topics.containsKey(name)) throw new TopicExistsException("topic already exists: " + name);
        long existing = 0;
        for (Topic t : topics.values()) existing += t.partitions.length;
        if (existing + partitions > config.maxTotalPartitions()) {
            throw new InvalidPartitionException("creating " + partitions + " partitions would exceed the broker-wide limit of "
                    + config.maxTotalPartitions() + " (" + existing + " exist)");
        }
        Path dir = topicsDir.resolve(name);
        if (Files.exists(dir)) deleteRecursively(dir); // incomplete earlier creation, never visible to producers
        Files.createDirectories(dir);
        Log[] logs = new Log[partitions];
        try {
            for (int i = 0; i < partitions; i++) {
                if (local == null || local.contains(i)) logs[i] = Log.open(dir.resolve("p-" + i), config.logConfig());
            }
            Path tmp = dir.resolve(PROPS + ".tmp");
            String localLine = local == null ? "" : "local=" + String.join(",", new TreeSet<>(local).stream().map(String::valueOf).toList()) + "\n";
            byte[] body = ("format.version=1\npartitions=" + partitions + "\n" + localLine).getBytes(StandardCharsets.UTF_8);
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ch.write(java.nio.ByteBuffer.wrap(body));
                ch.force(true);
            }
            Files.move(tmp, dir.resolve(PROPS), StandardCopyOption.ATOMIC_MOVE);
            Fs.fsyncDirectory(dir);
            Fs.fsyncDirectory(topicsDir);
        } catch (IOException | RuntimeException e) {
            closeAll(logs, e);
            throw e;
        }
        topics.put(name, new Topic(name, logs, createWriters(name, logs)));
    }

    private static void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    public Set<String> topics() {
        ensureOpen();
        return Collections.unmodifiableSet(new TreeSet<>(topics.keySet()));
    }

    public boolean hasTopic(String topic) {
        ensureOpen();
        return topics.containsKey(topic);
    }

    public int partitionCount(String topic) {
        ensureOpen();
        return topic(topic).partitions.length;
    }

    /**
     * Appends one record through the partition's write queue and waits for it to be durable (per the flush
     * policy).
     *
     * @throws BrokerOverloadedException     the queue is full; retriable
     * @throws PartitionUnavailableException the partition stopped after an I/O failure; restart to recover
     */
    public ProduceResult produce(String topic, int partition, byte[] key, byte[] value) throws IOException {
        return join(produceAsync(topic, partition, key, value));
    }

    /**
     * Like {@link #produce} but returns immediately. Invalid input (unknown topic, bad partition, null value,
     * oversize record) and a closed broker throw synchronously, so bad input never reaches the writer.
     * Overload and write failures arrive through the returned future.
     */
    public CompletableFuture<ProduceResult> produceAsync(String topic, int partition, byte[] key, byte[] value) {
        ensureOpen();
        Topic t = topic(topic);
        int count = t.partitions.length;
        int p = partition;
        if (p == -1) {
            p = key != null ? Partitioner.forKey(key, count) : t.partitioner.nextRoundRobin(count);
        } else {
            checkPartition(t, p);
        }
        int size = encodedSize(key, value);
        final int target = p;
        return t.writers[p]
                .submit(List.of(Log.Entry.of(key, value)), size)
                .thenApply(offset -> new ProduceResult(target, offset));
    }

    private int encodedSize(byte[] key, byte[] value) {
        if (value == null) throw new IllegalArgumentException("value must not be null");
        long size = (long) RecordFormat.MIN_RECORD_SIZE + (key == null ? 0 : key.length) + value.length;
        if (size > config.logConfig().maxRecordBytes()) {
            throw new RecordTooLargeException(
                    "record of " + size + " bytes exceeds maxRecordBytes " + config.logConfig().maxRecordBytes());
        }
        return (int) size;
    }

    private static <T> T join(CompletableFuture<T> f) throws IOException {
        try {
            return f.join();
        } catch (CompletionException e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            if (c instanceof RuntimeException r) throw r;
            if (c instanceof Error err) throw err;
            if (c instanceof IOException io) throw new UncheckedIOException(io);
            throw new RuntimeException(c);
        }
    }

    /** Appends all entries as one request (one contiguous run of offsets). Total encoded size must fit maxBatchBytes. */
    public long produceBatch(String topic, int partition, List<Log.Entry> entries) throws IOException {
        return join(produceBatchAsync(topic, partition, entries));
    }

    /** Like {@link #produceBatch(String, int, List)} but gives up after {@code timeout}; the request may still be written later. */
    public long produceBatch(String topic, int partition, List<Log.Entry> entries, java.time.Duration timeout)
            throws IOException, java.util.concurrent.TimeoutException, InterruptedException {
        try {
            return produceBatchAsync(topic, partition, entries).get(timeout.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            if (c instanceof RuntimeException r) throw r;
            if (c instanceof Error err) throw err;
            if (c instanceof IOException io) throw new UncheckedIOException(io);
            throw new RuntimeException(c);
        }
    }

    /** Appends all entries as one request without waiting; failures arrive through the future. */
    public CompletableFuture<Long> produceBatchAsync(String topic, int partition, List<Log.Entry> entries) {
        ensureOpen();
        Topic t = topic(topic);
        checkPartition(t, partition);
        if (entries.isEmpty()) throw new IllegalArgumentException("nothing to append");
        long total = 0;
        for (Log.Entry e : entries) total += encodedSize(e.key(), e.value());
        if (total > config.maxBatchBytes()) {
            throw new IllegalArgumentException(
                    "batch of " + total + " bytes exceeds maxBatchBytes " + config.maxBatchBytes());
        }
        return t.writers[partition].submit(List.copyOf(entries), (int) total);
    }

    /** For tests only. */
    void setAppenderDecorator(java.util.function.UnaryOperator<PartitionWriter.Appender> d) {
        this.appenderDecorator = d;
    }

    /** For tests only. */
    PartitionWriter writer(TopicPartition tp) {
        ensureOpen();
        Topic t = topic(tp.topic());
        checkPartition(t, tp.partition());
        return t.writers[tp.partition()];
    }

    public List<Record> fetch(String topic, int partition, long offset, int maxBytes) throws IOException {
        ensureOpen();
        Topic t = topic(topic);
        checkPartition(t, partition);
        return t.partitions[partition].read(offset, maxBytes);
    }

    public long startOffset(TopicPartition tp) {
        return log(tp).startOffset();
    }

    public long endOffset(TopicPartition tp) {
        return log(tp).endOffset();
    }

    /**
     * Records that {@code group} has consumed everything below the given offsets. The committed value is the
     * next offset the group will read (Kafka's convention), so after processing record N commit N + 1.
     * Entries merge into the group's existing commits. Every entry is validated before any is stored, so a
     * rejected call changes nothing. Committing exactly the end offset is allowed (caught up).
     *
     * @throws IllegalArgumentException if an offset is negative or beyond the partition's end offset
     */
    public void commitOffsets(String group, Map<TopicPartition, Long> offsets) throws IOException {
        ensureOpen();
        Names.validateGroup(group);
        if (offsets == null || offsets.isEmpty()) throw new IllegalArgumentException("offsets must not be empty");
        for (Map.Entry<TopicPartition, Long> e : offsets.entrySet()) {
            TopicPartition tp = e.getKey();
            long end = log(tp).endOffset(); // throws UnknownTopicException / InvalidPartitionException
            long off = e.getValue();
            if (off < 0 || off > end) {
                throw new IllegalArgumentException("cannot commit offset " + off + " beyond end " + end + " of " + tp);
            }
        }
        this.offsets.commit(group, Map.copyOf(offsets));
    }

    /** The next offset {@code group} will read for {@code tp}, or empty if it never committed one. */
    public OptionalLong committedOffset(String group, TopicPartition tp) {
        ensureOpen();
        Names.validateGroup(group);
        return offsets.committed(group, tp);
    }

    /** All committed offsets of {@code group} (unmodifiable copy; empty if none). */
    public Map<TopicPartition, Long> committedOffsets(String group) {
        ensureOpen();
        Names.validateGroup(group);
        return offsets.committed(group);
    }

    /**
     * Records the group has yet to read: {@code endOffset - committed}, where no commit counts as the start
     * offset. If retention deleted records past the committed offset, lag still counts from the committed
     * offset, and the consumer's next fetch will get OffsetOutOfRangeException.
     */
    public long lag(String group, TopicPartition tp) {
        long end = endOffset(tp);
        long from = committedOffset(group, tp).orElseGet(() -> startOffset(tp));
        return end - from;
    }

    /**
     * The local log of a partition this node hosts, for the replication layer (follower appends, truncation,
     * leader reads). Application code must use produce and fetch instead.
     */
    public Log replicaLog(TopicPartition tp) {
        return log(tp);
    }

    /** Directory of a hosted partition; replication keeps its leader epoch checkpoint there. */
    public Path partitionDir(TopicPartition tp) {
        log(tp); // validates that the partition is hosted here
        return topicsDir.resolve(tp.topic()).resolve("p-" + tp.partition());
    }

    private Log log(TopicPartition tp) {
        ensureOpen();
        Topic t = topic(tp.topic());
        checkPartition(t, tp.partition());
        return t.partitions[tp.partition()];
    }

    private Topic topic(String name) {
        Topic t = name == null ? null : topics.get(name);
        if (t == null) throw new UnknownTopicException("unknown topic: " + name);
        return t;
    }

    private static void checkPartition(Topic t, int p) {
        if (p < 0 || p >= t.partitions.length) {
            throw new InvalidPartitionException(
                    "partition " + p + " out of range [0, " + t.partitions.length + ") for topic " + t.name);
        }
        if (t.partitions[p] == null) {
            throw new InvalidPartitionException("partition " + p + " of topic " + t.name + " is not hosted on this node");
        }
    }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("broker is closed");
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        IOException first = null;
        for (Topic t : topics.values()) {
            for (PartitionWriter w : t.writers) if (w != null) w.close(); // drain before the logs close
            for (Log l : t.partitions) {
                if (l == null) continue;
                try {
                    l.close();
                } catch (IOException e) {
                    if (first == null) first = e;
                    else first.addSuppressed(e);
                }
            }
        }
        topics.clear();
        if (first != null) throw first;
    }
}
