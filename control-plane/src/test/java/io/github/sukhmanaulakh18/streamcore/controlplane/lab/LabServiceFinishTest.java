package io.github.sukhmanaulakh18.streamcore.controlplane.lab;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.WebhookEvents;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class LabServiceFinishTest {

    @Test
    void aFailingFinalStatusUpdateIsRetriedUntilItSucceeds() {
        WorkspaceTx tx = mock(WorkspaceTx.class);
        AtomicInteger calls = new AtomicInteger();
        doAnswer(i -> {
            if (calls.incrementAndGet() < 3) {
                throw new IllegalStateException("database unavailable");
            }
            ((Runnable) i.getArgument(1)).run();
            return null;
        }).when(tx).inWorkspace(any(UUID.class), any(Runnable.class));
        LabRepository repository = mock(LabRepository.class);
        LabService service = new LabService(mock(LabGateway.class), repository, tx, mock(AuditLog.class),
                JsonMapper.builder().build(), new StreamcoreProperties(null, null, null, null, null, null, null, null, null,
                        null, new StreamcoreProperties.Lab(1, null, 8666, "127.0.0.1", 0, "h", null, null, null), null),
                Clock.systemUTC(), mock(WebhookEvents.class));
        service.finishBackoffMillis = 1;
        UUID ws = UUID.randomUUID();
        UUID id = UUID.randomUUID();

        service.finish(ws, id, "passed", null, null);

        verify(repository, times(1)).finish(eq(ws), eq(id), eq("passed"), any(), any(), any());
        org.assertj.core.api.Assertions.assertThat(calls).hasValue(3);
        service.shutdown();
    }
}
