package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(5)
class ProtocolReaderTest {

    private static ProtocolReader reader(ByteBuffer b) {
        return new ProtocolReader(b);
    }

    @Test
    void stringLongerThanRemainingIsMalformed() {
        ByteBuffer b = ByteBuffer.allocate(5).putShort((short) 100).put(new byte[3]).flip();
        assertThatThrownBy(() -> reader(b).readString()).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void negativeStringLengthIsMalformed() {
        ByteBuffer b = ByteBuffer.allocate(2).putShort((short) -1).flip();
        assertThatThrownBy(() -> reader(b).readString()).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void negativeBytesLengthIsMalformed() {
        ByteBuffer b = ByteBuffer.allocate(4).putInt(-1).flip();
        assertThatThrownBy(() -> reader(b).readBytes()).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void hugeBytesLengthIsMalformedWithoutAllocation() {
        ByteBuffer b = ByteBuffer.allocate(4).putInt(Integer.MAX_VALUE).flip();
        assertThatThrownBy(() -> reader(b).readBytes()).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void nullableBytesMinusOneIsNullAndMinusTwoIsMalformed() {
        ByteBuffer ok = ByteBuffer.allocate(4).putInt(-1).flip();
        assertThat(reader(ok).readNullableBytes()).isNull();
        ByteBuffer bad = ByteBuffer.allocate(4).putInt(-2).flip();
        assertThatThrownBy(() -> reader(bad).readNullableBytes()).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void hugeArrayCountIsMalformedWithoutAllocation() {
        ByteBuffer b = ByteBuffer.allocate(8).putInt(Integer.MAX_VALUE).putInt(0).flip();
        assertThatThrownBy(() -> reader(b).readArrayCount(1)).isInstanceOf(MalformedFrameException.class);
        ByteBuffer neg = ByteBuffer.allocate(4).putInt(-1).flip();
        assertThatThrownBy(() -> reader(neg).readArrayCount(1)).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void arrayCountMustFitMinimumItemSize() {
        ByteBuffer b = ByteBuffer.allocate(12).putInt(3).put(new byte[8]).flip();
        assertThatThrownBy(() -> reader(b).readArrayCount(4)).isInstanceOf(MalformedFrameException.class);
        ByteBuffer ok = ByteBuffer.allocate(12).putInt(2).put(new byte[8]).flip();
        assertThat(reader(ok).readArrayCount(4)).isEqualTo(2);
    }

    @Test
    void truncatedFixedWidthReadsAreMalformed() {
        assertThatThrownBy(() -> reader(ByteBuffer.allocate(1)).readInt16()).isInstanceOf(MalformedFrameException.class);
        assertThatThrownBy(() -> reader(ByteBuffer.allocate(3)).readInt32()).isInstanceOf(MalformedFrameException.class);
        assertThatThrownBy(() -> reader(ByteBuffer.allocate(7)).readInt64()).isInstanceOf(MalformedFrameException.class);
        assertThatThrownBy(() -> reader(ByteBuffer.allocate(0)).readInt8()).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void expectEndRejectsLeftovers() {
        ProtocolReader r = reader(ByteBuffer.allocate(1));
        assertThatThrownBy(r::expectEnd).isInstanceOf(MalformedFrameException.class);
        r.readInt8();
        r.expectEnd();
    }
}
