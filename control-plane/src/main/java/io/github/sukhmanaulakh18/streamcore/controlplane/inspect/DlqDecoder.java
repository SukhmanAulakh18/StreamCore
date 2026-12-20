package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.DlqInfo;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Payload;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RawHeader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Reads the error headers that dead letter publishers add (ADR-0019): Spring Kafka's {@code kafka_dlt-*} headers and
 * plain {@code x-exception-message}, {@code x-original-topic}, {@code x-original-partition},
 * {@code x-original-offset}. Text goes through the same redaction and truncation as every other payload (T-9). Spring
 * writes the partition as a 4-byte big-endian int and the offset as an 8-byte big-endian long, while other producers
 * write decimal text; both are accepted. A value made only of ASCII digits is read as text, so a 4- or 8-byte binary
 * value whose every byte happens to be a digit character would be misread (partition and offset numbers that large
 * and that regular do not occur in practice).
 */
@Component
public class DlqDecoder {

    static final String SPRING_MESSAGE = "kafka_dlt-exception-message";
    static final String SPRING_CLASS = "kafka_dlt-exception-fqcn";
    static final String SPRING_TOPIC = "kafka_dlt-original-topic";
    static final String SPRING_PARTITION = "kafka_dlt-original-partition";
    static final String SPRING_OFFSET = "kafka_dlt-original-offset";
    static final String PLAIN_MESSAGE = "x-exception-message";
    static final String PLAIN_TOPIC = "x-original-topic";
    static final String PLAIN_PARTITION = "x-original-partition";
    static final String PLAIN_OFFSET = "x-original-offset";

    private final PayloadDecoder decoder;

    public DlqDecoder(PayloadDecoder decoder) {
        this.decoder = decoder;
    }

    /** Null when the record carries none of the known headers. */
    public DlqInfo decode(List<RawHeader> headers) {
        if (headers.isEmpty()) {
            return null;
        }
        String message = text(headers, SPRING_MESSAGE, PLAIN_MESSAGE);
        String exceptionClass = text(headers, SPRING_CLASS);
        String topic = text(headers, SPRING_TOPIC, PLAIN_TOPIC);
        Integer partition = partition(first(headers, SPRING_PARTITION, PLAIN_PARTITION));
        Long offset = offset(first(headers, SPRING_OFFSET, PLAIN_OFFSET));
        if (message == null && exceptionClass == null && topic == null && partition == null && offset == null) {
            return null;
        }
        return new DlqInfo(message, exceptionClass, topic, partition, offset);
    }

    private static byte[] first(List<RawHeader> headers, String... names) {
        for (String name : names) {
            for (RawHeader h : headers) {
                if (h.key().equals(name) && h.value() != null) {
                    return h.value();
                }
            }
        }
        return null;
    }

    private String text(List<RawHeader> headers, String... names) {
        byte[] raw = first(headers, names);
        if (raw == null) {
            return null;
        }
        Payload p = decoder.decode(raw, false).payload();
        return "base64".equals(p.encoding()) ? null : p.text();
    }

    static Integer partition(byte[] raw) {
        if (raw == null) {
            return null;
        }
        if (isDigits(raw)) {
            Long v = parse(raw);
            return v == null || v > Integer.MAX_VALUE ? null : Integer.valueOf(v.intValue());
        }
        if (raw.length == Integer.BYTES) {
            int v = ByteBuffer.wrap(raw).getInt();
            return v < 0 ? null : v;
        }
        return null;
    }

    static Long offset(byte[] raw) {
        if (raw == null) {
            return null;
        }
        if (isDigits(raw)) {
            return parse(raw);
        }
        if (raw.length == Long.BYTES) {
            long v = ByteBuffer.wrap(raw).getLong();
            return v < 0 ? null : v;
        }
        return null;
    }

    private static boolean isDigits(byte[] raw) {
        if (raw.length == 0 || raw.length > 19) {
            return false;
        }
        for (byte b : raw) {
            if (b < '0' || b > '9') {
                return false;
            }
        }
        return true;
    }

    private static Long parse(byte[] raw) {
        try {
            return Long.parseLong(new String(raw, StandardCharsets.US_ASCII));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
