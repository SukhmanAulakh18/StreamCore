package io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Bodies of the offset reset operations, named and shaped as in docs/api/openapi.yaml. */
public final class OffsetResetDtos {

    private OffsetResetDtos() {}

    public static final String EARLIEST = "earliest";
    public static final String LATEST = "latest";
    public static final String TIMESTAMP = "timestamp";
    public static final String OFFSET = "offset";
    public static final String SHIFT = "shift";

    /** Request body; every field is validated by {@link OffsetResetService}. */
    public record Create(
            String clusterId, String group, String topic, List<Integer> partitions, Target target, String reason) {}

    /** Only the field that belongs to {@code kind} is set: a timestamp, offsets per partition, or a shift. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Target(String kind, String timestamp, Map<Integer, Long> offsets, Long shift) {}

    /** {@code currentOffset} is null when the group has no commit on the partition. */
    public record PartitionPlan(int partition, Long currentOffset, long newOffset, long skipped, long reread) {}

    public record Plan(boolean production, List<PartitionPlan> partitions, long skipped, long reread) {}

    /** {@code clusterName} is set only once the cluster has been deleted. */
    public record OffsetReset(
            UUID id, String status, UUID clusterId, @JsonInclude(JsonInclude.Include.NON_NULL) String clusterName,
            String group, String topic, Target target, String reason, Plan plan, UserView requestedBy,
            UserView approvedBy, Instant createdAt, Instant updatedAt, Instant expiresAt, String error,
            boolean proposedByModel, UUID proposalReportId) {}

    public record Approve(String confirmGroup) {}

    /** The request and whether an earlier one with the same idempotency key created it. */
    public record Created(OffsetReset reset, boolean existing) {}

    public static final class Status {
        public static final String PENDING = "pending";
        /** Approved and being applied: it ends as applied or failed within seconds. */
        public static final String APPROVED = "approved";
        public static final String APPLIED = "applied";
        public static final String FAILED = "failed";
        public static final String REJECTED = "rejected";
        public static final String CANCELLED = "cancelled";
        public static final String EXPIRED = "expired";

        public static final List<String> ALL =
                List.of(PENDING, APPROVED, APPLIED, FAILED, REJECTED, CANCELLED, EXPIRED);

        private Status() {}
    }
}
