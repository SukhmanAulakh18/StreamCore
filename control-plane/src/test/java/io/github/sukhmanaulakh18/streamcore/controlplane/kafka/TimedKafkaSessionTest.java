package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics.Operation;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.common.errors.GroupAuthorizationException;
import org.apache.kafka.common.errors.SaslAuthenticationException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.Test;

class TimedKafkaSessionTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final StreamcoreMetrics metrics = new StreamcoreMetrics(registry);

    private long count(String outcome) {
        return registry.timer("streamcore.kafka.admin", "operation", "list_topics", "outcome", outcome).count();
    }

    private void fail(RuntimeException e) {
        assertThatThrownBy(() -> TimedKafkaSession.timed(metrics, Operation.LIST_TOPICS, () -> {
            throw e;
        })).isSameAs(e);
    }

    @Test
    void failuresAreClassifiedIntoAFixedSetAndRethrown() {
        fail(new TimeoutException("slow broker-1.internal"));
        fail(new SaslAuthenticationException("user alice"));
        fail(new GroupAuthorizationException("group payments"));
        fail(new IllegalStateException("anything"));
        TimedKafkaSession.timed(metrics, Operation.LIST_TOPICS, () -> "ok");
        assertThat(count("timeout")).isOne();
        assertThat(count("authentication")).isOne();
        assertThat(count("authorization")).isOne();
        assertThat(count("error")).isOne();
        assertThat(count("success")).isOne();
    }
}
