package io.github.sukhmanaulakh18.streamcore.client;

import java.time.Instant;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** The response and request shapes of the parts of the API the client covers; see {@code docs/api/openapi.yaml}. */
public final class Models {

    private Models() {}

    public record Workspace(String id, String slug, String name) {}

    public record Membership(Workspace workspace, String role) {}

    public record User(String id, String email, String displayName) {}

    public record Cluster(
            String id, String name, String bootstrapServers, String securityProtocol, JsonNode credentialSummary,
            boolean isSandbox, Instant createdAt, Instant updatedAt) {}

    public record TopicSummary(
            String name, int partitionCount, int replicationFactor, boolean internal, Long messageCount, String dlq) {}

    /** {@code configs} may hold {@code retention.ms} and {@code cleanup.policy} only. */
    public record TopicCreate(String name, int partitions, int replicationFactor, java.util.Map<String, String> configs) {}

    public record PartitionInfo(
            int partition, Integer leader, List<Integer> replicas, List<Integer> inSyncReplicas, Long startOffset,
            Long endOffset) {}

    public record TopicDetail(String name, boolean internal, String dlq, List<PartitionInfo> partitions, JsonNode configs) {}

    public record GroupSummary(String groupId, String state, int members, Long totalLag) {}

    public record Assignment(String topic, int partition) {}

    public record GroupMember(String memberId, String clientId, String host, List<Assignment> assignments) {}

    public record PartitionLag(
            String topic, int partition, Long committedOffset, Long endOffset, Long lag, String memberId) {}

    public record GroupDetail(
            String groupId, String state, List<GroupMember> members, List<PartitionLag> partitions, Long totalLag) {}

    public record DiagnosticCounts(int critical, int warning, int info) {}

    public record DiagnosticSummary(
            String id, String clusterId, String status, Instant startedAt, Instant finishedAt, String startedBy,
            DiagnosticCounts counts, String error) {}

    public record Evidence(
            String kind, String topic, Integer partition, String group, String metric, String value, String threshold) {}

    public record Finding(
            String ruleId, String severity, String title, String explanation, List<Evidence> evidence,
            List<String> nextChecks) {}

    /** {@code snapshot} and {@code model} are left as JSON: they are large and nothing here needs their fields. */
    public record DiagnosticReport(
            String id, String workspaceId, String clusterId, String status, Instant startedAt, Instant finishedAt,
            String startedBy, JsonNode snapshot, List<Finding> findings, JsonNode model, String error) {}

    public record ReplaySource(
            String clusterId, String topic, int partition, long fromOffset, long toOffset, String filter) {}

    public record ReplayTarget(String clusterId, String topic, Integer partition) {}

    /** Null fields are left out, so the server's defaults apply. */
    public record ReplayOptions(
            Boolean keepKeys, Boolean keepHeaders, Boolean keepTimestamps, Integer recordsPerSecond, Integer maxRecords) {}

    public record ReplayCreate(ReplaySource source, ReplayTarget target, ReplayOptions options) {}

    /** {@code samples} are redacted events, left as JSON. */
    public record ReplayPlan(
            long records, long bytes, Long firstOffset, Long lastOffset, boolean production, List<JsonNode> samples) {}

    public record ReplayJob(
            String id, String status, ReplaySource source, ReplayTarget target, ReplayOptions options, ReplayPlan plan,
            long recordsDone, Long lastSourceOffset, User requestedBy, User approvedBy, Instant createdAt,
            Instant updatedAt, Instant expiresAt, String error) {}

    /** One page of a list. */
    record Page<T>(List<T> items, String nextCursor) {}
}
