package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import java.util.UUID;

/**
 * Work that belongs to the deletion of a cluster, run inside its transaction with the cluster row locked. Throwing
 * refuses the deletion.
 */
public interface ClusterDeletionHook {

    void beforeDelete(UUID workspaceId, UUID clusterId, String name);
}
