package io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterDeletionHook;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * What a cluster's deletion does to its offset resets: pending ones are cancelled and audited, one being applied
 * refuses the deletion, and all of them keep the cluster's name.
 */
@Component
class OffsetResetClusterDeletion implements ClusterDeletionHook {

    private static final String REASON = "cluster deleted";

    private final OffsetResetRepository repository;
    private final AuditLog audit;
    private final Clock clock;

    OffsetResetClusterDeletion(OffsetResetRepository repository, AuditLog audit, Clock clock) {
        this.repository = repository;
        this.audit = audit;
        this.clock = clock;
    }

    @Override
    public void beforeDelete(UUID workspaceId, UUID clusterId, String name) {
        List<OffsetResetRepository.Open> open = repository.lockOpen(workspaceId, clusterId);
        if (open.stream().anyMatch(r -> OffsetResetDtos.Status.APPROVED.equals(r.status()))) {
            throw ApiException.conflict("An offset reset on this cluster is being applied. Try again in a moment.");
        }
        repository.rememberClusterName(workspaceId, clusterId, name);
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        for (OffsetResetRepository.Open r : open) {
            repository.cancelForDeletedCluster(workspaceId, r.id(), REASON, now);
            Map<String, Object> details = OffsetResetService.details(
                    repository.find(workspaceId, r.id()).orElseThrow());
            details.put("reason", REASON);
            audit.append(workspaceId, "offset_reset.cancelled", r.id().toString(), details);
        }
    }
}
