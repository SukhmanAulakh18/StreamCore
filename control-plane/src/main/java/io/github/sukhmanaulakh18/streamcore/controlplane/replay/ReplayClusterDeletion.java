package io.github.sukhmanaulakh18.streamcore.controlplane.replay;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterDeletionHook;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Job;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Status;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * What a cluster's deletion does to its replays (as source or target): planned and approved ones are cancelled and
 * audited, a running one refuses the deletion, and all of them keep the cluster's name.
 */
@Component
class ReplayClusterDeletion implements ClusterDeletionHook {

    static final String REASON = "cluster deleted";

    private final ReplayRepository repository;
    private final AuditLog audit;
    private final Clock clock;

    ReplayClusterDeletion(ReplayRepository repository, AuditLog audit, Clock clock) {
        this.repository = repository;
        this.audit = audit;
        this.clock = clock;
    }

    @Override
    public void beforeDelete(UUID workspaceId, UUID clusterId, String name) {
        // Locked, so a worker cannot claim one of them between this check and the commit.
        List<ReplayRepository.OpenJob> open = repository.lockOpen(workspaceId, clusterId);
        if (open.stream().anyMatch(j -> Status.RUNNING.equals(j.status()))) {
            throw ApiException.conflict("A replay that uses this cluster is running. Cancel it or wait for it to "
                    + "finish, then delete the cluster.");
        }
        repository.rememberClusterName(workspaceId, clusterId, name);
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        for (ReplayRepository.OpenJob job : open) {
            repository.cancelForDeletedCluster(workspaceId, job.id(), REASON, now);
            Job cancelled = repository.find(workspaceId, job.id()).orElseThrow().job();
            Map<String, Object> details = ReplayService.details(cancelled);
            details.put("reason", REASON);
            audit.append(workspaceId, "replay.cancelled", job.id().toString(), details);
        }
    }
}
