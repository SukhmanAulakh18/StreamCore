package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import java.io.IOException;

/** What the wire server needs from a cluster node. Absent (null) in single-node mode. */
public interface ClusterService {
    int nodeId();

    /** This node's local metadata; may lag the controller. */
    ClusterView view();

    /** Data path of replication: high watermarks, replica fetch, epoch queries. */
    ReplicaManager replicas();

    /** Creates a topic through the controller with the default replication factor, min(3, nodes). */
    void createTopic(String name, int partitions) throws IOException;
}
