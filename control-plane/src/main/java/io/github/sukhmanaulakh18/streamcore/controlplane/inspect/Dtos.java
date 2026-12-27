package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import java.util.List;
import java.util.Map;

/** Response bodies, named and shaped as in docs/api/openapi.yaml. */
public final class Dtos {

    private Dtos() {}

    public record ConnectionTest(boolean ok, long latencyMs, String clusterId, Integer brokerCount, Integer controllerId, String error) {}

    public record TopicSummary(
            String name, int partitionCount, int replicationFactor, boolean internal, long messageCount, String dlq) {}

    public record TopicSettings(Boolean dlq) {}

    public record DlqList(List<TopicSummary> items) {}

    public record PartitionInfo(
            int partition, Integer leader, List<Integer> replicas, List<Integer> inSyncReplicas,
            long startOffset, long endOffset) {}

    public record TopicDetail(
            String name, boolean internal, String dlq, List<PartitionInfo> partitions, Map<String, String> configs) {}

    public record Payload(String encoding, String text, long sizeBytes, boolean truncated, boolean redacted) {

        /** Size only. The encoding is fixed so it does not say what the content looks like. */
        static Payload hidden(Payload p) {
            return p == null ? null : new Payload("utf8", null, p.sizeBytes(), false, true);
        }
    }

    public record Header(String key, Payload value) {}

    /** Decoded error headers of common frameworks; any field may be null. See {@link DlqDecoder}. */
    public record DlqInfo(
            String exceptionMessage, String exceptionClass, String originalTopic, Integer originalPartition,
            Long originalOffset) {}

    public record Event(
            int partition, long offset, String timestamp, Payload key, Payload value, List<Header> headers, DlqInfo dlq,
            Boolean redacted) {

        public Event {
            // Boolean, not boolean: replay plans stored before ADR-0026 have no such field.
            redacted = redacted != null && redacted;
        }

        /**
         * The event for a caller below the workspace's payload role (ADR-0026): positions, sizes and header names stay,
         * keys, values, header values and the DLQ fields decoded from headers go.
         */
        public Event withoutContent() {
            return new Event(partition, offset, timestamp, Payload.hidden(key), Payload.hidden(value),
                    headers.stream().map(h -> new Header(h.key(), Payload.hidden(h.value()))).toList(), null, true);
        }
    }

    public record EventPage(
            List<Event> items, int partition, long startOffset, long endOffset, Long nextOffset,
            int scanned, boolean scanLimitReached) {}

    public record GroupSummary(String groupId, String state, int members, long totalLag) {}

    public record Assignment(String topic, int partition) {}

    public record Member(String memberId, String clientId, String host, List<Assignment> assignments) {}

    public record PartitionLag(String topic, int partition, long committedOffset, long endOffset, long lag, String memberId) {}

    public record GroupDetail(String groupId, String state, List<Member> members, List<PartitionLag> partitions, long totalLag) {}
}
