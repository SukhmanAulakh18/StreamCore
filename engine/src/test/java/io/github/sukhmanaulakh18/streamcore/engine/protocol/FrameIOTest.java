package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

class FrameIOTest {

    private static byte[] frame(int size, int actualBody) {
        ByteBuffer b = ByteBuffer.allocate(4 + actualBody).putInt(size);
        for (int i = 0; i < actualBody; i++) {
            b.put((byte) i);
        }
        return b.array();
    }

    @Test
    void cleanEofReturnsNull() throws IOException {
        assertThat(FrameIO.readFrame(new ByteArrayInputStream(new byte[0]), 100)).isNull();
    }

    @Test
    void eofMidSizeThrows() {
        assertThatThrownBy(() -> FrameIO.readFrame(new ByteArrayInputStream(new byte[] {0, 0}), 100))
                .isInstanceOf(EOFException.class);
    }

    @Test
    void eofMidBodyThrows() {
        assertThatThrownBy(() -> FrameIO.readFrame(new ByteArrayInputStream(frame(20, 10)), 100))
                .isInstanceOf(EOFException.class);
    }

    @Test
    void readsExactFrameAndLeavesNextFrame() throws IOException {
        byte[] two = new byte[frame(8, 8).length * 2];
        System.arraycopy(frame(8, 8), 0, two, 0, 12);
        System.arraycopy(frame(8, 8), 0, two, 12, 12);
        ByteArrayInputStream in = new ByteArrayInputStream(two);
        assertThat(FrameIO.readFrame(in, 100).remaining()).isEqualTo(8);
        assertThat(in.available()).isEqualTo(12);
        assertThat(FrameIO.readFrame(in, 100).remaining()).isEqualTo(8);
        assertThat(FrameIO.readFrame(in, 100)).isNull();
    }

    @Test
    void oversizeFrameRejectedWithoutConsumingBody() {
        ByteArrayInputStream in = new ByteArrayInputStream(frame(1000, 50));
        assertThatThrownBy(() -> FrameIO.readFrame(in, 100)).isInstanceOf(FrameTooLargeException.class);
        assertThat(in.available()).isEqualTo(50);
    }

    @Test
    void hugeSizeRejectedWithoutAllocation() {
        ByteArrayInputStream in = new ByteArrayInputStream(frame(Integer.MAX_VALUE, 0));
        assertThatThrownBy(() -> FrameIO.readFrame(in, 1 << 20)).isInstanceOf(FrameTooLargeException.class);
    }

    @Test
    void undersizeFrameRejectedWithoutConsumingBody() {
        ByteArrayInputStream in = new ByteArrayInputStream(frame(3, 3));
        assertThatThrownBy(() -> FrameIO.readFrame(in, 100)).isInstanceOf(MalformedFrameException.class);
        assertThat(in.available()).isEqualTo(3);
        ByteArrayInputStream neg = new ByteArrayInputStream(frame(-5, 3));
        assertThatThrownBy(() -> FrameIO.readFrame(neg, 100)).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void customMinimumAllowsSmallResponseFrames() throws IOException {
        assertThat(FrameIO.readFrame(new ByteArrayInputStream(frame(7, 7)), 100, 6).remaining()).isEqualTo(7);
    }

    @Test
    void writeFrameWritesAllBytes() throws IOException {
        ByteBuffer f = Codec.encodeRequest(3, new HealthRequest());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameIO.writeFrame(out, f);
        assertThat(out.size()).isEqualTo(12);
        ByteBuffer body = FrameIO.readFrame(new ByteArrayInputStream(out.toByteArray()), 100);
        assertThat(Codec.decodeRequest(body).header().correlationId()).isEqualTo(3);
        assertThat(f.remaining()).isEqualTo(12); // caller's buffer position untouched
    }
}
