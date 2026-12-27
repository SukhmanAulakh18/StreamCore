package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import java.util.UUID;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Event;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.EventPage;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.PartitionMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ScanResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/** Read-only event browsing: bounded, redacted, truncated (T-8, T-9). */
@Service
public class EventService {

    static final int MAX_SCAN = 10_000;
    static final int DEFAULT_LIMIT = 50;
    static final int MAX_LIMIT = 200;
    static final int MAX_FROM_END = 10_000;
    static final int MAX_FILTER = 200;

    private final SessionRunner runner;
    private final EventMapper mapper;

    public EventService(SessionRunner runner, EventMapper mapper) {
        this.runner = runner;
        this.mapper = mapper;
    }

    public EventPage browse(
            UUID ws, String clusterId, String topic, Integer partition, Long fromOffset, Integer fromEnd,
            Integer limitParam, String filter, boolean contentVisible) {
        List<ApiException.FieldError> errors = new ArrayList<>();
        if (partition == null || partition < 0) {
            errors.add(new ApiException.FieldError("partition", "Is required and must be 0 or greater."));
        }
        if (fromOffset != null && fromOffset < 0) {
            errors.add(new ApiException.FieldError("fromOffset", "Must be 0 or greater."));
        }
        if (fromEnd != null && (fromEnd < 1 || fromEnd > MAX_FROM_END)) {
            errors.add(new ApiException.FieldError("fromEnd", "Must be between 1 and " + MAX_FROM_END + "."));
        }
        if (limitParam != null && (limitParam < 1 || limitParam > MAX_LIMIT)) {
            errors.add(new ApiException.FieldError("limit", "Must be between 1 and " + MAX_LIMIT + "."));
        }
        if (filter != null && filter.length() > MAX_FILTER) {
            errors.add(new ApiException.FieldError("filter", "Must be at most " + MAX_FILTER + " characters."));
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        // A filter tells the caller whether hidden content matches.
        if (!contentVisible && filter != null && !filter.isEmpty()) {
            throw ApiException.forbidden("Filtering by content needs a role that may see payloads in this workspace.");
        }
        int limit = limitParam == null ? DEFAULT_LIMIT : limitParam;
        String needle = EventMapper.needle(filter);

        return runner.run(ws, clusterId, session -> {
            if (!TopicService.TOPIC_NAME.matcher(topic).matches()) {
                throw ApiException.notFound("Topic");
            }
            List<TopicMetadata> found = session.describeTopics(List.of(topic));
            if (found.isEmpty()) {
                throw ApiException.notFound("Topic");
            }
            PartitionMetadata bounds = found.get(0).partitions().stream()
                    .filter(p -> p.partition() == partition).findFirst()
                    .orElseThrow(() -> ApiException.validation("partition", "Partition does not exist."));
            long start = bounds.startOffset();
            long end = bounds.endOffset();
            long from;
            if (fromOffset != null) {
                from = Math.min(Math.max(fromOffset, start), end);
            } else if (fromEnd != null) {
                from = Math.max(start, end - fromEnd);
            } else {
                from = start;
            }
            if (from >= end) {
                return new EventPage(List.of(), partition, start, end, null, 0, false);
            }
            List<Event> items = new ArrayList<>();
            ScanResult scan = session.scan(topic, partition, from, end, MAX_SCAN, record -> {
                if (mapper.matches(record, needle)) {
                    Event event = mapper.toEvent(record);
                    items.add(contentVisible ? event : event.withoutContent());
                }
                return items.size() >= limit;
            });
            return new EventPage(items, partition, start, end, scan.nextOffset(), scan.scanned(), scan.limitReached());
        });
    }
}
