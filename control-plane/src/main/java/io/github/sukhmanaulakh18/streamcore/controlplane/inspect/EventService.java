package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import java.util.UUID;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Event;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.EventPage;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Header;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Payload;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.PayloadDecoder.Decoded;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.PartitionMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RawHeader;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RawRecord;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ScanResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
    private final PayloadDecoder decoder;

    public EventService(SessionRunner runner, PayloadDecoder decoder, StreamcoreProperties properties) {
        this.runner = runner;
        this.decoder = decoder;
    }

    public EventPage browse(
            UUID ws, String clusterId, String topic, Integer partition, Long fromOffset, Integer fromEnd,
            Integer limitParam, String filter) {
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
        int limit = limitParam == null ? DEFAULT_LIMIT : limitParam;
        String needle = filter == null || filter.isEmpty() ? null : filter.toLowerCase(Locale.ROOT);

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
                Event event = toEvent(record, needle);
                if (event != null) {
                    items.add(event);
                }
                return items.size() >= limit;
            });
            return new EventPage(items, partition, start, end, scan.nextOffset(), scan.scanned(), scan.limitReached());
        });
    }

    /** Returns the event, or null when a filter is set and the redacted key and value do not contain it. */
    private Event toEvent(RawRecord r, String needle) {
        boolean search = needle != null;
        Decoded key = decoder.decode(r.key(), search);
        Decoded value = decoder.decode(r.value(), search);
        if (search && !contains(key, needle) && !contains(value, needle)) {
            return null;
        }
        List<Header> headers = new ArrayList<>();
        for (RawHeader h : r.headers()) {
            Payload payload;
            if (decoder.isDenied(h.key())) {
                payload = decoder.redactedHeader(h.value());
            } else {
                Decoded d = decoder.decode(h.value(), false);
                payload = d == null ? null : d.payload();
            }
            headers.add(new Header(h.key(), payload));
        }
        return new Event(
                r.partition(), r.offset(), Instant.ofEpochMilli(Math.max(0, r.timestampMs())).toString(),
                key == null ? null : key.payload(), value == null ? null : value.payload(), headers);
    }

    private static boolean contains(Decoded d, String needle) {
        return d != null && d.searchText() != null && d.searchText().toLowerCase(Locale.ROOT).contains(needle);
    }
}
