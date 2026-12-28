package io.github.sukhmanaulakh18.streamcore.demo;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.errors.TopicExistsException;

/** Creates the demo topics, waiting for Kafka to become reachable. */
final class Topics {

    private static final List<NewTopic> TOPICS = List.of(
            new NewTopic(RecordGenerator.ORDERS, 6, (short) 1),
            new NewTopic(RecordGenerator.PAYMENTS, 3, (short) 1),
            new NewTopic(RecordGenerator.CUSTOMER_EVENTS, 3, (short) 1),
            new NewTopic(RecordGenerator.ORDERS_DLQ, 1, (short) 1));

    private Topics() {}

    /** Retries with backoff until {@code patience} has passed, then throws with a message that names the address. */
    static void ensure(String bootstrap, Duration patience) throws InterruptedException {
        long deadline = System.nanoTime() + patience.toNanos();
        long backoffMs = 500;
        Exception last = null;
        while (true) {
            try (Admin admin = Admin.create(Map.<String, Object>of(
                    AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                    AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000,
                    AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 5000))) {
                admin.describeCluster().nodes().get(5, TimeUnit.SECONDS);
                for (NewTopic topic : TOPICS) {
                    try {
                        admin.createTopics(List.of(topic)).all().get(10, TimeUnit.SECONDS);
                    } catch (ExecutionException e) {
                        if (!(e.getCause() instanceof TopicExistsException)) {
                            throw e;
                        }
                    }
                }
                return;
            } catch (ExecutionException | java.util.concurrent.TimeoutException | RuntimeException e) {
                last = e;
            }
            if (System.nanoTime() + backoffMs * 1_000_000 > deadline) {
                throw new IllegalStateException("Kafka at " + bootstrap + " was not usable within "
                        + patience.toSeconds() + " s (last error: " + last + ")");
            }
            Thread.sleep(backoffMs);
            backoffMs = Math.min(backoffMs * 2, 5000);
        }
    }
}
