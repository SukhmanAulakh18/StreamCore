package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class CodecTest {

    /** Strips the size prefix, checking it matches. */
    static ByteBuffer body(ByteBuffer frame) {
        ByteBuffer f = frame.duplicate();
        int size = f.getInt();
        assertThat(size).isEqualTo(f.remaining());
        return f.slice();
    }

    static byte[] bytes(ByteBuffer b) {
        byte[] out = new byte[b.remaining()];
        b.duplicate().get(out);
        return out;
    }

    /** Encode, decode, re-encode; the bytes must be identical (records hold byte[] so no equals). */
    private static DecodedRequest roundTrip(Request r) {
        ByteBuffer frame = Codec.encodeRequest(77, r);
        DecodedRequest d = Codec.decodeRequest(body(frame));
        assertThat(d.header()).isEqualTo(new RequestHeader(r.apiKey(), (short) 1, 77));
        assertThat(bytes(Codec.encodeRequest(77, d.request()))).isEqualTo(bytes(frame));
        return d;
    }

    private static DecodedResponse roundTrip(Response r) {
        ByteBuffer frame = Codec.encodeResponse(5, r);
        DecodedResponse d = Codec.decodeResponse(r.apiKey(), body(frame));
        assertThat(d.correlationId()).isEqualTo(5);
        assertThat(d.errorCode()).isEqualTo(ErrorCode.NONE);
        assertThat(bytes(Codec.encodeResponse(5, d.response()))).isEqualTo(bytes(frame));
        return d;
    }

    @Test
    void healthRoundTrip() {
        assertThat(roundTrip(new HealthRequest()).request()).isEqualTo(new HealthRequest());
        assertThat(roundTrip(new HealthResponse((byte) 1)).response()).isEqualTo(new HealthResponse((byte) 1));
    }

    @Test
    void metadataRoundTrip() {
        assertThat(roundTrip(new MetadataRequest(List.of())).request()).isEqualTo(new MetadataRequest(List.of()));
        assertThat(roundTrip(new MetadataRequest(List.of("a", "b"))).request())
                .isEqualTo(new MetadataRequest(List.of("a", "b")));
        MetadataResponse resp = new MetadataResponse(List.of(
                new TopicMetadata("a", (short) 0, 3), new TopicMetadata("b", (short) 5, 0)));
        assertThat(roundTrip(resp).response()).isEqualTo(resp);
        assertThat(roundTrip(new MetadataResponse(List.of())).response()).isEqualTo(new MetadataResponse(List.of()));
    }

    @Test
    void createTopicRoundTrip() {
        assertThat(roundTrip(new CreateTopicRequest("orders", 4)).request())
                .isEqualTo(new CreateTopicRequest("orders", 4));
        assertThat(roundTrip(new CreateTopicResponse()).response()).isEqualTo(new CreateTopicResponse());
    }

    @Test
    void produceRoundTripPreservesNullVersusEmptyKey() {
        ProduceRequest req = new ProduceRequest("t", 2, List.of(
                new ProduceRecord(10L, null, new byte[] {1, 2}),
                new ProduceRecord(11L, new byte[0], new byte[0]),
                new ProduceRecord(12L, new byte[] {9}, new byte[] {3})));
        ProduceRequest got = (ProduceRequest) roundTrip(req).request();
        assertThat(got.topic()).isEqualTo("t");
        assertThat(got.partition()).isEqualTo(2);
        assertThat(got.records().get(0).key()).isNull();
        assertThat(got.records().get(1).key()).isNotNull().isEmpty();
        assertThat(got.records().get(0).value()).containsExactly(1, 2);
        assertThat(got.records().get(2).timestamp()).isEqualTo(12L);
        assertThat(roundTrip(new ProduceResponse(3, 99L)).response()).isEqualTo(new ProduceResponse(3, 99L));
    }

    @Test
    void produceWithBrokerChosenPartitionAllowsOneRecord() {
        ProduceRequest req = new ProduceRequest("t", -1, List.of(new ProduceRecord(1, null, new byte[] {1})));
        assertThat(((ProduceRequest) roundTrip(req).request()).partition()).isEqualTo(-1);
    }

    @Test
    void fetchRoundTrip() {
        assertThat(roundTrip(new FetchRequest("t", 1, 42L, 1024)).request())
                .isEqualTo(new FetchRequest("t", 1, 42L, 1024));
        FetchResponse resp = new FetchResponse(0, 5, List.of(
                new FetchedRecord(3, 100, null, new byte[] {1}),
                new FetchedRecord(4, 101, new byte[0], new byte[0])));
        FetchResponse got = (FetchResponse) roundTrip(resp).response();
        assertThat(got.startOffset()).isZero();
        assertThat(got.endOffset()).isEqualTo(5);
        assertThat(got.records().get(0).key()).isNull();
        assertThat(got.records().get(1).key()).isNotNull().isEmpty();
        FetchResponse empty = new FetchResponse(7, 7, List.of());
        assertThat(roundTrip(empty).response()).isEqualTo(empty);
    }

    @Test
    void offsetsRoundTrip() {
        CommitOffsetRequest c = new CommitOffsetRequest("g", "t", 0, 12L);
        assertThat(roundTrip(c).request()).isEqualTo(c);
        assertThat(roundTrip(new CommitOffsetResponse()).response()).isEqualTo(new CommitOffsetResponse());
        FetchOffsetRequest f = new FetchOffsetRequest("g", "t", 1);
        assertThat(roundTrip(f).request()).isEqualTo(f);
        FetchOffsetResponse fr = new FetchOffsetResponse(-1, 20);
        assertThat(roundTrip(fr).response()).isEqualTo(fr);
    }

    @Test
    void maxLengthStringRoundTrips() {
        String max = "x".repeat(32767);
        CreateTopicRequest req = new CreateTopicRequest(max, 1);
        assertThat(((CreateTopicRequest) roundTrip(req).request()).topic()).isEqualTo(max);
        assertThatThrownBy(() -> Codec.encodeRequest(1, new CreateTopicRequest("x".repeat(32768), 1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void errorResponseRoundTrip() {
        DecodedResponse d = Codec.decodeResponse(ApiKey.PRODUCE,
                body(Codec.encodeError(9, ErrorCode.OVERLOADED, "slow down")));
        assertThat(d.correlationId()).isEqualTo(9);
        assertThat(d.errorCode()).isEqualTo(ErrorCode.OVERLOADED);
        assertThat(d.errorCode().retriable()).isTrue();
        assertThat(d.message()).isEqualTo("slow down");
        assertThat(d.response()).isNull();
        assertThat(Codec.decodeResponse(ApiKey.FETCH, body(Codec.encodeError(1, ErrorCode.NONE.equals(null)
                ? ErrorCode.NONE : ErrorCode.INVALID_REQUEST, null))).message()).isEmpty();
    }

    @Test
    void errorMessageTruncationKeepsValidUtf8() {
        String msg = "\u20ac".repeat(500); // 3 bytes each, 1500 bytes
        DecodedResponse d = Codec.decodeResponse(ApiKey.FETCH,
                body(Codec.encodeError(1, ErrorCode.INVALID_REQUEST, msg)));
        assertThat(d.message().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(1024);
        assertThat(d.message()).matches("(\u20ac)+");
        assertThat(d.message().length()).isEqualTo(341);
    }

    @Test
    void unknownErrorCodeMapsToUnknownServerError() {
        assertThat(ErrorCode.fromCode((short) 999)).isEqualTo(ErrorCode.UNKNOWN_SERVER_ERROR);
        assertThat(ErrorCode.fromCode((short) 11)).isEqualTo(ErrorCode.OVERLOADED);
        assertThat(ApiKey.fromCode((short) 99)).isNull();
    }

    private static ByteBuffer header(int api, int version, int corr) {
        return ByteBuffer.allocate(8).putShort((short) api).putShort((short) version).putInt(corr).flip();
    }

    @Test
    void unknownApiCarriesCorrelationId() {
        assertThatThrownBy(() -> Codec.decodeRequest(header(99, 1, 1234)))
                .isInstanceOfSatisfying(UnknownApiException.class, e -> assertThat(e.correlationId()).isEqualTo(1234));
    }

    @Test
    void unsupportedVersionCarriesCorrelationId() {
        assertThatThrownBy(() -> Codec.decodeRequest(header(0, 2, 4321)))
                .isInstanceOfSatisfying(UnsupportedVersionException.class,
                        e -> assertThat(e.correlationId()).isEqualTo(4321));
    }

    @Test
    void trailingByteIsMalformedWithCorrelationId() {
        ByteBuffer b = ByteBuffer.allocate(9).put(header(0, 1, 55)).put((byte) 0).flip();
        assertThatThrownBy(() -> Codec.decodeRequest(b))
                .isInstanceOfSatisfying(MalformedFrameException.class, e -> assertThat(e.correlationId()).isEqualTo(55));
    }

    @Test
    void shortHeaderIsMalformedWithoutCorrelationId() {
        assertThatThrownBy(() -> Codec.decodeRequest(ByteBuffer.allocate(3)))
                .isInstanceOfSatisfying(MalformedFrameException.class, e -> assertThat(e.correlationId()).isEqualTo(-1));
    }

    @Test
    void produceAutoPartitionWithTwoRecordsIsMalformed() {
        ProduceRequest req = new ProduceRequest("t", -1, List.of(
                new ProduceRecord(1, null, new byte[0]), new ProduceRecord(2, null, new byte[0])));
        ByteBuffer b = body(Codec.encodeRequest(1, req));
        assertThatThrownBy(() -> Codec.decodeRequest(b)).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void produceWithNoRecordsIsMalformed() {
        ByteBuffer b = body(Codec.encodeRequest(1, new ProduceRequest("t", 0, List.of())));
        assertThatThrownBy(() -> Codec.decodeRequest(b)).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void fetchWithZeroMaxBytesIsMalformed() {
        ByteBuffer b = body(Codec.encodeRequest(1, new FetchRequest("t", 0, 0, 0)));
        assertThatThrownBy(() -> Codec.decodeRequest(b)).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void negativePartitionIsMalformed() {
        ByteBuffer b = body(Codec.encodeRequest(1, new FetchRequest("t", -1, 0, 10)));
        assertThatThrownBy(() -> Codec.decodeRequest(b)).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void invalidUtf8StringIsMalformed() {
        ByteBuffer b = ByteBuffer.allocate(8 + 2 + 1 + 4)
                .put(header(2, 1, 1)).putShort((short) 1).put((byte) 0xFF).putInt(1).flip();
        assertThatThrownBy(() -> Codec.decodeRequest(b)).isInstanceOf(MalformedFrameException.class);
    }
}
