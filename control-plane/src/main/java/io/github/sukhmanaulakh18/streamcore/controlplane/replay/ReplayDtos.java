package io.github.sukhmanaulakh18.streamcore.controlplane.replay;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Event;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Bodies of the replay operations, named and shaped as in docs/api/openapi.yaml. */
public final class ReplayDtos {

    private ReplayDtos() {}

    public static final int DEFAULT_RECORDS_PER_SECOND = 500;
    public static final int MAX_RECORDS_PER_SECOND = 10_000;
    public static final int DEFAULT_MAX_RECORDS = 100_000;
    public static final int MAX_MAX_RECORDS = 1_000_000;

    /** Request body; every field is validated by {@link ReplayService}. Cluster ids are text so a bad one is a 400. */
    public record Create(CreateSource source, CreateTarget target, CreateOptions options) {}

    public record CreateSource(String clusterId, String topic, Integer partition, Long fromOffset, Long toOffset, String filter) {}

    public record CreateTarget(String clusterId, String topic, Integer partition) {}

    public record CreateOptions(
            Boolean keepKeys, Boolean keepHeaders, Boolean keepTimestamps, Integer recordsPerSecond, Integer maxRecords) {}

    /** {@code clusterName} is set only once the cluster has been deleted. */
    public record Source(
            UUID clusterId, String topic, int partition, long fromOffset, long toOffset, String filter,
            @JsonInclude(JsonInclude.Include.NON_NULL) String clusterName) {

        Source(UUID clusterId, String topic, int partition, long fromOffset, long toOffset, String filter) {
            this(clusterId, topic, partition, fromOffset, toOffset, filter, null);
        }

        Source named(String name) {
            return new Source(clusterId, topic, partition, fromOffset, toOffset, filter, name);
        }
    }

    /** {@code clusterName} is set only once the cluster has been deleted. */
    public record Target(
            UUID clusterId, String topic, Integer partition,
            @JsonInclude(JsonInclude.Include.NON_NULL) String clusterName) {

        Target(UUID clusterId, String topic, Integer partition) {
            this(clusterId, topic, partition, null);
        }

        Target named(String name) {
            return new Target(clusterId, topic, partition, name);
        }
    }

    public record Options(
            boolean keepKeys, boolean keepHeaders, boolean keepTimestamps, int recordsPerSecond, int maxRecords) {}

    public record Plan(
            long records, long bytes, Long firstOffset, Long lastOffset, boolean production, List<Event> samples) {}

    public record Job(
            UUID id, String status, Source source, Target target, Options options, Plan plan, long recordsDone,
            Long lastSourceOffset, UserView requestedBy, UserView approvedBy, Instant createdAt, Instant updatedAt,
            Instant expiresAt, String error, boolean proposedByModel, UUID proposalReportId) {}

    /**
     * A replay a person plans from a model's proposal (ADR-0028). {@code link} runs with the new job's id in the
     * transaction that stores the job; throwing there leaves no job behind.
     */
    public record ModelOrigin(UUID reportId, java.util.function.Consumer<UUID> link) {}

    public record Approve(String confirmTopic) {}

    /** The job and whether an earlier request with the same idempotency key created it. */
    public record Created(Job job, boolean existing) {}

    public static final class Status {
        public static final String PLANNED = "planned";
        public static final String APPROVED = "approved";
        public static final String RUNNING = "running";
        public static final String SUCCEEDED = "succeeded";
        public static final String FAILED = "failed";
        public static final String CANCELLED = "cancelled";
        public static final String REJECTED = "rejected";
        public static final String EXPIRED = "expired";

        public static final List<String> ALL = List.of(
                PLANNED, APPROVED, RUNNING, SUCCEEDED, FAILED, CANCELLED, REJECTED, EXPIRED);

        private Status() {}
    }
}
