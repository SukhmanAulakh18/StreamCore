package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.DlqInfo;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RawHeader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class DlqDecoderTest {

    private final DlqDecoder decoder = new DlqDecoder(new PayloadDecoder(4096, List.of("password")));

    private static RawHeader h(String key, String value) {
        return new RawHeader(key, value.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void noKnownHeaderMeansNull() {
        assertThat(decoder.decode(List.of())).isNull();
        assertThat(decoder.decode(List.of(h("trace", "x")))).isNull();
    }

    @Test
    void binaryAndTextNumbersDecodeTheSame() {
        assertThat(DlqDecoder.partition(ByteBuffer.allocate(4).putInt(12).array())).isEqualTo(12);
        assertThat(DlqDecoder.partition("12".getBytes(StandardCharsets.UTF_8))).isEqualTo(12);
        assertThat(DlqDecoder.offset(ByteBuffer.allocate(8).putLong(987_654_321_012L).array())).isEqualTo(987_654_321_012L);
        assertThat(DlqDecoder.offset("987654321012".getBytes(StandardCharsets.UTF_8))).isEqualTo(987_654_321_012L);
        // text of exactly the binary width is still text
        assertThat(DlqDecoder.partition("1234".getBytes(StandardCharsets.UTF_8))).isEqualTo(1234);
        assertThat(DlqDecoder.offset("12345678".getBytes(StandardCharsets.UTF_8))).isEqualTo(12_345_678L);
    }

    @Test
    void garbageNumbersAreNull() {
        assertThat(DlqDecoder.partition(new byte[] {1, 2, 3})).isNull();
        assertThat(DlqDecoder.partition(ByteBuffer.allocate(4).putInt(-1).array())).isNull();
        assertThat(DlqDecoder.offset(ByteBuffer.allocate(8).putLong(-5).array())).isNull();
        assertThat(DlqDecoder.offset("12ab".getBytes(StandardCharsets.UTF_8))).isNull();
        assertThat(DlqDecoder.offset("99999999999999999999".getBytes(StandardCharsets.UTF_8))).isNull();
        assertThat(DlqDecoder.partition("99999999999".getBytes(StandardCharsets.UTF_8))).isNull();
        assertThat(DlqDecoder.partition(new byte[0])).isNull();
    }

    @Test
    void springHeadersWinOverPlainOnesPerField() {
        DlqInfo info = decoder.decode(List.of(
                h("x-exception-message", "plain"), h("kafka_dlt-exception-message", "spring"),
                h("x-original-topic", "plain-topic"), h("x-original-offset", "5")));
        assertThat(info.exceptionMessage()).isEqualTo("spring");
        assertThat(info.originalTopic()).isEqualTo("plain-topic");
        assertThat(info.originalOffset()).isEqualTo(5);
        assertThat(info.originalPartition()).isNull();
        assertThat(info.exceptionClass()).isNull();
    }

    @Test
    void messagesAreRedactedAndNonTextIsNull() {
        DlqInfo info = decoder.decode(List.of(h("kafka_dlt-exception-message", "{\"password\":\"p\",\"e\":\"x\"}"),
                new RawHeader("kafka_dlt-exception-fqcn", new byte[] {(byte) 0xff, (byte) 0xfe})));
        assertThat(info.exceptionMessage()).contains("[REDACTED]").doesNotContain("\"p\"");
        assertThat(info.exceptionClass()).isNull();
    }
}
