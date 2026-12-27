package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Event;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Header;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Payload;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.PayloadDecoder.Decoded;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RawHeader;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RawRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * Raw record to API event: redacted, truncated, with decoded DLQ headers. The same matching and rendering serves the
 * event browser and the replay dry run, so a replay filter selects exactly what the browser shows for that filter.
 */
@Component
public class EventMapper {

    private final PayloadDecoder decoder;
    private final DlqDecoder dlq;

    public EventMapper(PayloadDecoder decoder, DlqDecoder dlq) {
        this.decoder = decoder;
        this.dlq = dlq;
    }

    /** The lower-cased filter, or null when there is none. */
    public static String needle(String filter) {
        return filter == null || filter.isEmpty() ? null : filter.toLowerCase(Locale.ROOT);
    }

    /** True when there is no filter or the redacted key or value contains it (case-insensitive). */
    public boolean matches(RawRecord r, String needle) {
        if (needle == null) {
            return true;
        }
        return contains(decoder.decode(r.key(), true), needle) || contains(decoder.decode(r.value(), true), needle);
    }

    public Event toEvent(RawRecord r) {
        Decoded key = decoder.decode(r.key(), false);
        Decoded value = decoder.decode(r.value(), false);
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
                key == null ? null : key.payload(), value == null ? null : value.payload(), headers,
                dlq.decode(r.headers()), false);
    }

    private static boolean contains(Decoded d, String needle) {
        return d != null && d.searchText() != null && d.searchText().toLowerCase(Locale.ROOT).contains(needle);
    }
}
