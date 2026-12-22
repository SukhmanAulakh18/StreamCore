package io.github.sukhmanaulakh18.streamcore.controlplane.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.ClusterConnection;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaGateway;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

class StreamServiceTest {

    private static StreamService service(int global, int perWorkspace, int timeoutSeconds) {
        ClusterService clusters = mock(ClusterService.class);
        when(clusters.connection(any(), any())).thenReturn(ClusterConnection.plaintext("localhost:1"));
        KafkaGateway gateway = mock(KafkaGateway.class);
        when(gateway.open(any())).thenAnswer(i -> mock(KafkaSession.class));
        StreamcoreProperties props = new StreamcoreProperties(null, null, null,
                new StreamcoreProperties.Stream(global, 15, perWorkspace, timeoutSeconds),
                null, null, null, null, null, null, null, null);
        return new StreamService(clusters, gateway, mock(ScheduledExecutorService.class), JsonMapper.builder().build(), props);
    }

    @Test
    void oneWorkspaceCannotTakeAllGlobalSlotsAndAnotherWorkspaceStillGetsOne() {
        StreamService streams = service(6, 4, 300);
        UUID busy = UUID.randomUUID();
        for (int i = 0; i < 4; i++) {
            streams.open(busy, "c", null);
        }
        assertThatThrownBy(() -> streams.open(busy, "c", null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        // two global slots are left for everyone else
        streams.open(UUID.randomUUID(), "c", null);
        streams.open(UUID.randomUUID(), "c", null);
        assertThatThrownBy(() -> streams.open(UUID.randomUUID(), "c", null)).isInstanceOf(ApiException.class);
    }

    @Test
    void emittersTimeOutAfterTheConfiguredTime() {
        SseEmitter emitter = service(16, 4, 300).open(UUID.randomUUID(), "c", null);
        assertThat(emitter.getTimeout()).isEqualTo(300_000L);
        assertThat(service(16, 4, 7).open(UUID.randomUUID(), "c", null).getTimeout()).isEqualTo(7_000L);
    }
}
