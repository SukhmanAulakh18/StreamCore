package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import java.util.ArrayList;
import java.util.List;

/** Per-partition leadership is listed in {@code partitions}, indexed by partition id. */
public record TopicMetadata(String topic, short errorCode, int partitionCount, List<PartitionMetadata> partitions) {
    /** Single-node form: every partition is led by broker 0 at epoch 0. */
    public TopicMetadata(String topic, short errorCode, int partitionCount) {
        this(topic, errorCode, partitionCount, singleNode(partitionCount));
    }

    private static List<PartitionMetadata> singleNode(int count) {
        List<PartitionMetadata> l = new ArrayList<>(count);
        for (int i = 0; i < count; i++) l.add(new PartitionMetadata(i, 0, 0));
        return List.copyOf(l);
    }
}
