package io.github.sukhmanaulakh18.streamcore.demo;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

/** The demo workload: one producer thread, three consumer groups and a status line every 10 s. */
public final class DemoApp implements AutoCloseable {

    public static final String BILLING = "billing-service";
    public static final String FULFILLMENT = "fulfillment";
    public static final String ANALYTICS = "analytics";

    private static final double ORDERS_SHARE = 0.5;
    private static final double PAYMENTS_SHARE = 0.35;
    private static final double FULFILLMENT_SPEED = 0.6;
    private static final long LAG_HIGH = 3000;
    private static final long LAG_LOW = 500;

    private final DemoConfig config;
    private final Map<String, AtomicLong> sent = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> lag = new ConcurrentHashMap<>();
    private final List<KafkaConsumer<?, ?>> consumers = new ArrayList<>();
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running = true;
    private KafkaProducer<String, byte[]> producer;

    public DemoApp(DemoConfig config) {
        this.config = config;
    }

    /** Creates the topics (waiting up to {@code patience} for Kafka) and starts every thread. */
    public void start(Duration patience) throws InterruptedException {
        Topics.ensure(config.bootstrap(), patience);
        producer = new KafkaProducer<>(producerProps());
        thread("producer", this::produce);
        thread("billing-service", () -> consume(BILLING, RecordGenerator.PAYMENTS, Pace.FULL));
        thread("fulfillment", () -> consume(FULFILLMENT, RecordGenerator.ORDERS, Pace.SLOW));
        thread("analytics", () -> consume(ANALYTICS, RecordGenerator.CUSTOMER_EVENTS, Pace.EVERY_10_SECONDS));
        thread("status", this::logStatus);
    }

    @Override
    public void close() {
        running = false;
        synchronized (consumers) {
            consumers.forEach(KafkaConsumer::wakeup);
        }
        threads.forEach(Thread::interrupt);
        for (Thread t : threads) {
            try {
                t.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (producer != null) {
            producer.close(Duration.ofSeconds(5));
        }
    }

    private void thread(String name, Runnable body) {
        Thread t = new Thread(body, name);
        threads.add(t);
        t.start();
    }

    private Properties producerProps() {
        Properties p = new Properties();
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, config.bootstrap());
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        p.put(ProducerConfig.LINGER_MS_CONFIG, "5");
        return p;
    }

    private static final long FAILURE_EVERY_MS = 20_000;

    private void produce() {
        RecordGenerator gen = new RecordGenerator(config.seed());
        java.util.Random topicPicker = new java.util.Random(config.seed() ^ 0x5DEECE66DL);
        long tickMs = 100;
        double perTick = config.rate() * tickMs / 1000.0;
        double owed = 0;
        long nextXss = 0;
        long nextFailure = 0;
        try {
            while (running) {
                long now = System.currentTimeMillis();
                if (now >= nextXss) {
                    send(gen.xssEvent());
                    nextXss = now + 60_000;
                }
                if (now >= nextFailure) {
                    send(gen.failedOrder());
                    nextFailure = now + FAILURE_EVERY_MS;
                }
                owed += perTick;
                for (; owed >= 1; owed--) {
                    double r = topicPicker.nextDouble();
                    send(gen.next(r < ORDERS_SHARE ? RecordGenerator.ORDERS
                            : r < ORDERS_SHARE + PAYMENTS_SHARE ? RecordGenerator.PAYMENTS
                            : RecordGenerator.CUSTOMER_EVENTS));
                }
                Thread.sleep(tickMs);
            }
        } catch (InterruptedException e) {
            // closing
        }
    }

    private void send(RecordGenerator.Rec rec) {
        ProducerRecord<String, byte[]> pr = new ProducerRecord<>(rec.topic(), rec.key(), rec.value());
        rec.headers().forEach((k, v) -> pr.headers().add(k, v.getBytes(StandardCharsets.UTF_8)));
        producer.send(pr, (meta, err) -> {
            if (err == null) {
                counter(sent, rec.topic()).incrementAndGet();
            } else if (running) {
                System.err.println("send to " + rec.topic() + " failed: " + err);
            }
        });
    }

    private enum Pace { FULL, SLOW, EVERY_10_SECONDS }

    private void consume(String group, String topic, Pace pace) {
        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, config.bootstrap());
        p.put(ConsumerConfig.GROUP_ID_CONFIG, group);
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "50");
        double slowPerSecond = config.rate() * ORDERS_SHARE * FULFILLMENT_SPEED;
        boolean catchingUp = false;
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(p)) {
            synchronized (consumers) {
                consumers.add(consumer);
            }
            consumer.subscribe(List.of(topic));
            while (running) {
                ConsumerRecords<String, byte[]> records = consumer.poll(Duration.ofSeconds(pace == Pace.EVERY_10_SECONDS ? 3 : 1));
                consumer.commitSync();
                long total = 0;
                var ends = consumer.endOffsets(consumer.assignment());
                for (TopicPartition tp : consumer.assignment()) {
                    total += Math.max(0, ends.get(tp) - consumer.position(tp));
                }
                lag.computeIfAbsent(group, g -> new AtomicLong()).set(total);
                if (pace == Pace.SLOW) {
                    catchingUp = catchingUp ? total >= LAG_LOW : total > LAG_HIGH;
                    if (!catchingUp) {
                        Thread.sleep((long) (records.count() * 1000 / slowPerSecond));
                    }
                } else if (pace == Pace.EVERY_10_SECONDS) {
                    Thread.sleep(10_000);
                }
            }
        } catch (WakeupException | InterruptedException e) {
            // closing
        } catch (RuntimeException e) {
            if (running) {
                System.err.println("consumer " + group + " stopped: " + e);
            }
        }
    }

    private void logStatus() {
        Map<String, Long> last = new ConcurrentHashMap<>();
        try {
            while (running) {
                Thread.sleep(10_000);
                StringBuilder line = new StringBuilder(Instant.now().toString()).append(" sent/s");
                for (String topic : List.of(RecordGenerator.ORDERS, RecordGenerator.PAYMENTS, RecordGenerator.CUSTOMER_EVENTS)) {
                    long total = counter(sent, topic).get();
                    line.append(' ').append(topic).append('=').append((total - last.getOrDefault(topic, 0L)) / 10.0);
                    last.put(topic, total);
                }
                line.append(" lag");
                for (String group : List.of(BILLING, FULFILLMENT, ANALYTICS)) {
                    line.append(' ').append(group).append('=').append(counter(lag, group).get());
                }
                System.out.println(line);
            }
        } catch (InterruptedException e) {
            // closing
        }
    }

    private static AtomicLong counter(Map<String, AtomicLong> map, String key) {
        return map.computeIfAbsent(key, k -> new AtomicLong());
    }
}
