package io.github.sukhmanaulakh18.streamcore.controlplane.replay;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Event;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.EventMapper;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.PartitionMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RawRecord;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ScanResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Options;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Plan;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Source;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * The dry run (ADR-0019): reads the source range with an assigned consumer, applies the filter to the redacted text
 * exactly as the event browser does, and counts. Nothing is written anywhere. Scanning runs in cycles of at most
 * {@link #CYCLE_RECORDS} records (the same bound the event browser uses per call) until the range is done, more than
 * {@code maxRecords} records match, {@code planMaxScanned} records were read or {@code planDeadline} passed.
 */
@Component
public class ReplayPlanner {

    static final int CYCLE_RECORDS = 10_000;
    static final int MAX_SAMPLES = 20;

    private final EventMapper mapper;
    private final StreamcoreProperties properties;

    public ReplayPlanner(EventMapper mapper, StreamcoreProperties properties) {
        this.mapper = mapper;
        this.properties = properties;
    }

    /**
     * @throws ApiException 404 when the source topic does not exist, 400 for a missing partition, 422 when the range
     *         starts before the earliest retained offset, is empty, or is too large to plan
     */
    public Plan plan(KafkaSession session, Source source, Options options, boolean production) {
        PartitionMetadata bounds = bounds(session, source);
        if (source.fromOffset() < bounds.startOffset()) {
            throw ApiException.unprocessable("The range starts at offset " + source.fromOffset()
                    + " but the earliest retained offset of the partition is " + bounds.startOffset() + ".");
        }
        long last = Math.min(source.toOffset(), bounds.endOffset() - 1);
        if (source.fromOffset() > last) {
            throw empty();
        }
        String needle = EventMapper.needle(source.filter());
        Counter counter = new Counter(options.maxRecords());
        long deadline = System.nanoTime() + properties.replay().planDeadline().toNanos();
        long next = source.fromOffset();
        long scanned = 0;
        while (true) {
            long remainingMs = (deadline - System.nanoTime()) / 1_000_000;
            if (remainingMs <= 0) {
                throw ApiException.unprocessable("The range could not be scanned in "
                        + properties.replay().planDeadline().toSeconds() + " seconds; use a smaller range or a filter.");
            }
            ScanResult r = session.scan(source.topic(), source.partition(), next, last + 1, CYCLE_RECORDS, remainingMs,
                    record -> counter.accept(record, needle));
            scanned += r.scanned();
            if (counter.overflow) {
                throw ApiException.unprocessable("More than " + options.maxRecords()
                        + " records match; raise maxRecords (at most " + ReplayDtos.MAX_MAX_RECORDS
                        + ") or narrow the range or filter.");
            }
            if (r.nextOffset() == null) {
                break;
            }
            next = r.nextOffset();
            if (scanned > properties.replay().planMaxScanned()) {
                throw ApiException.unprocessable("The range is too large to plan: more than "
                        + properties.replay().planMaxScanned() + " records would have to be read.");
            }
        }
        if (counter.records == 0) {
            throw empty();
        }
        return new Plan(counter.records, counter.bytes, counter.first, counter.last, production, counter.samples);
    }

    /** The partition's current offsets; used again at approval. */
    PartitionMetadata bounds(KafkaSession session, Source source) {
        List<TopicMetadata> found = session.describeTopics(List.of(source.topic()));
        if (found.isEmpty()) {
            throw ApiException.notFound("Source topic");
        }
        return found.get(0).partitions().stream().filter(p -> p.partition() == source.partition()).findFirst()
                .orElseThrow(() -> ApiException.validation("source.partition", "Partition does not exist."));
    }

    private static ApiException empty() {
        return ApiException.unprocessable("No record in the range matches, so there is nothing to replay.");
    }

    private final class Counter {
        final long max;
        long records;
        long bytes;
        Long first;
        Long last;
        boolean overflow;
        final List<Event> samples = new ArrayList<>();

        Counter(long max) {
            this.max = max;
        }

        boolean accept(RawRecord r, String needle) {
            if (!mapper.matches(r, needle)) {
                return false;
            }
            if (records >= max) {
                overflow = true;
                return true;
            }
            records++;
            bytes += (r.key() == null ? 0 : r.key().length) + (r.value() == null ? 0 : r.value().length);
            if (first == null) {
                first = r.offset();
            }
            last = r.offset();
            if (samples.size() < MAX_SAMPLES) {
                samples.add(mapper.toEvent(r));
            }
            return false;
        }
    }
}
