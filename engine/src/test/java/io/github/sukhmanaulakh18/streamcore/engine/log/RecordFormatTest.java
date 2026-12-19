package io.github.sukhmanaulakh18.streamcore.engine.log;

import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.bytes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

class RecordFormatTest {

    private static ByteBuffer encode(long offset, byte[] key, byte[] value) {
        ByteBuffer buf = ByteBuffer.allocate(RecordFormat.sizeOf(key, value));
        RecordFormat.write(buf, offset, 1_700_000_000_000L, key, value);
        assertThat(buf.hasRemaining()).isFalse();
        return buf.flip();
    }

    @Test
    void roundTripsKeyValueOffsetAndTimestamp() {
        Record r = RecordFormat.read(encode(42, bytes("k"), bytes("hello")));
        assertThat(r).isEqualTo(new Record(42, 1_700_000_000_000L, bytes("k"), bytes("hello")));
    }

    @Test
    void distinguishesNullKeyFromEmptyKey() {
        assertThat(RecordFormat.read(encode(0, null, bytes("v"))).key()).isNull();
        assertThat(RecordFormat.read(encode(0, new byte[0], bytes("v"))).key()).isEmpty();
    }

    @Test
    void emptyValueIsAllowed() {
        assertThat(RecordFormat.read(encode(0, null, new byte[0])).value()).isEmpty();
    }

    @Test
    void detectsAnySingleFlippedBit() {
        ByteBuffer good = encode(7, bytes("key"), bytes("payload"));
        // Every byte after the length and CRC fields is covered by the checksum.
        for (int i = RecordFormat.LENGTH_FIELD + 4; i < good.limit(); i++) {
            ByteBuffer bad = ByteBuffer.allocate(good.limit()).put(good.duplicate()).flip();
            bad.put(i, (byte) (bad.get(i) ^ 0x01));
            assertThatThrownBy(() -> RecordFormat.read(bad)).isInstanceOf(CorruptRecordException.class);
        }
    }

    @Test
    void rejectsLengthThatDoesNotMatchBuffer() {
        ByteBuffer buf = encode(0, null, bytes("abc"));
        ByteBuffer truncated = buf.duplicate().limit(buf.limit() - 1);
        assertThatThrownBy(() -> RecordFormat.read(truncated)).isInstanceOf(CorruptRecordException.class);
    }

    @Test
    void rejectsUnknownVersion() {
        ByteBuffer buf = encode(0, null, bytes("abc"));
        buf.put(RecordFormat.LENGTH_FIELD + 4, (byte) 2);
        assertThatThrownBy(() -> RecordFormat.read(buf)).isInstanceOf(CorruptRecordException.class);
    }
}
