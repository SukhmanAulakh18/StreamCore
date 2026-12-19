package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import java.util.UUID;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Assignment;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.GroupDetail;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.GroupSummary;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Member;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.PartitionLag;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.GroupMember;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.GroupMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Cursors;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Paging;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.common.TopicPartition;
import org.springframework.stereotype.Service;

@Service
public class ConsumerGroupService {

    private static final String DEAD = "DEAD";

    private final SessionRunner runner;

    public ConsumerGroupService(SessionRunner runner) {
        this.runner = runner;
    }

    public Paging.Page<GroupSummary> list(UUID ws, String clusterId, Integer limitParam, String cursor) {
        int limit = Paging.limit(limitParam);
        String after = cursor == null ? null : Cursors.decodeText(cursor);
        return runner.run(ws, clusterId, session -> {
            List<String> ids = session.listConsumerGroupIds().stream()
                    .filter(id -> after == null || id.compareTo(after) > 0)
                    .limit(limit + 1L)
                    .toList();
            boolean more = ids.size() > limit;
            List<String> pageIds = more ? ids.subList(0, limit) : ids;
            Map<String, GroupMetadata> described = session.describeGroups(pageIds);
            Map<String, Long> lags = totalLags(session, pageIds);
            List<GroupSummary> items = new ArrayList<>();
            for (String id : pageIds) {
                GroupMetadata g = described.get(id);
                items.add(new GroupSummary(
                        id, g == null ? "UNKNOWN" : g.state(), g == null ? 0 : g.members().size(), lags.getOrDefault(id, 0L)));
            }
            return new Paging.Page<>(items, more ? Cursors.encodeText(pageIds.get(limit - 1)) : null);
        });
    }

    public GroupDetail get(UUID ws, String clusterId, String groupId) {
        return runner.run(ws, clusterId, session -> {
            if (groupId.isEmpty() || groupId.length() > 255) {
                throw ApiException.notFound("Consumer group");
            }
            GroupMetadata group = session.describeGroups(List.of(groupId)).get(groupId);
            Map<TopicPartition, Long> committed = session.committedOffsets(List.of(groupId)).getOrDefault(groupId, Map.of());
            if (group == null || (DEAD.equals(group.state()) && committed.isEmpty())) {
                throw ApiException.notFound("Consumer group");
            }
            Map<TopicPartition, Long> ends = session.endOffsets(committed.keySet());
            Map<TopicPartition, String> owner = new HashMap<>();
            for (GroupMember m : group.members()) {
                m.assignments().forEach(tp -> owner.put(tp, m.memberId()));
            }
            List<PartitionLag> partitions = new ArrayList<>();
            long total = 0;
            for (Map.Entry<TopicPartition, Long> e : committed.entrySet()) {
                TopicPartition tp = e.getKey();
                long end = ends.getOrDefault(tp, e.getValue());
                long lag = Math.max(0, end - e.getValue());
                total += lag;
                partitions.add(new PartitionLag(tp.topic(), tp.partition(), e.getValue(), end, lag, owner.get(tp)));
            }
            partitions.sort(Comparator.comparing(PartitionLag::topic).thenComparingInt(PartitionLag::partition));
            List<Member> members = group.members().stream()
                    .map(m -> new Member(m.memberId(), m.clientId(), m.host(), m.assignments().stream()
                            .sorted(Comparator.comparing(TopicPartition::topic).thenComparingInt(TopicPartition::partition))
                            .map(tp -> new Assignment(tp.topic(), tp.partition())).toList()))
                    .toList();
            return new GroupDetail(groupId, group.state(), members, partitions, total);
        });
    }

    /** Total lag per group: sum of max(0, end - committed) over committed partitions. */
    public static Map<String, Long> totalLags(KafkaSession session, Collection<String> groupIds) {
        Map<String, Map<TopicPartition, Long>> committed = session.committedOffsets(groupIds);
        Set<TopicPartition> all = new HashSet<>();
        committed.values().forEach(m -> all.addAll(m.keySet()));
        Map<TopicPartition, Long> ends = session.endOffsets(all);
        Map<String, Long> result = new HashMap<>();
        for (String id : groupIds) {
            long total = 0;
            for (Map.Entry<TopicPartition, Long> e : committed.getOrDefault(id, Map.of()).entrySet()) {
                total += Math.max(0, ends.getOrDefault(e.getKey(), e.getValue()) - e.getValue());
            }
            result.put(id, total);
        }
        return result;
    }
}
