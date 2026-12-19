package io.github.sukhmanaulakh18.streamcore.controlplane.stream;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class StreamConfig {

    /** One scheduler shared by every stream; sized for the stream limit because Kafka calls block. */
    @Bean(destroyMethod = "shutdownNow")
    ScheduledExecutorService streamScheduler(StreamcoreProperties properties) {
        AtomicInteger n = new AtomicInteger();
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(
                Math.max(2, properties.stream().maxStreams()), r -> {
                    Thread t = new Thread(r, "stream-sampler-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }
}
