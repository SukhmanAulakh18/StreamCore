package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

/** Round trips of every v2 addition, plus rejection of v1 frames and malformed v2 fields. */
class CodecV2Test {

    private static byte[] bytes(ByteBuffer b) {
        return CodecTest.bytes(b);
    }

    private static void assertRequestRoundTrip(Request r) {
        ByteBuffer frame = Codec.encodeRequest(9, r);
        DecodedRequest d = Codec.decodeRequest(CodecTest.body(frame));
        assertThat(bytes(Codec.encodeRequest(9, d.request()))).isEqualTo(bytes(frame));
    }

    private static Response assertResponseRoundTrip(Response r) {
        ByteBuffer frame = Codec.encodeResponse(9, r);
        DecodedResponse d = Codec.decodeResponse(r.apiKey(), CodecTest.body(frame));
        assertThat(bytes(Codec.encodeResponse(9, d.response()))).isEqualTo(bytes(frame));
        return d.response();
    }

    @Provide
    Arbitrary<byte[]> blobs() {
        return Arbitraries.bytes().array(byte[].class).ofMaxSize(40);
    }

    @Property
    void produceWithEpochAndAcksRoundTrips(@ForAll @IntRange(min = -1, max = 1000) int epoch, @ForAll boolean all,
                                           @ForAll("blobs") byte[] value) {
        short acks = all ? ProduceRequest.ACKS_ALL : ProduceRequest.ACKS_LEADER;
        ProduceRequest req = new ProduceRequest("t", 0, List.of(new ProduceRecord(3, null, value)), epoch, acks);
        DecodedRequest d = Codec.decodeRequest(CodecTest.body(Codec.encodeRequest(1, req)));
        ProduceRequest got = (ProduceRequest) d.request();
        assertThat(got.leaderEpoch()).isEqualTo(epoch);
        assertThat(got.acks()).isEqualTo(acks);
        assertRequestRoundTrip(req);
    }

    @Property
    void fetchWithEpochRoundTrips(@ForAll @IntRange(min = -1, max = 1000) int epoch) {
        FetchRequest req = new FetchRequest("t", 2, 5, 100, epoch);
        assertThat(Codec.decodeRequest(CodecTest.body(Codec.encodeRequest(1, req))).request()).isEqualTo(req);
    }

    @Property
    void replicaFetchRequestRoundTrips(@ForAll @IntRange(min = 0, max = 50) int replica,
                                       @ForAll @IntRange(min = 0, max = 9) int partition,
                                       @ForAll @IntRange(min = 0, max = 100000) int offset,
                                       @ForAll @IntRange(min = -1, max = 50) int last,
                                       @ForAll @IntRange(min = -1, max = 50) int epoch,
                                       @ForAll @IntRange(min = 1, max = 100000) int max) {
        ReplicaFetchRequest req = new ReplicaFetchRequest(replica, "topic", partition, offset, last, epoch, max);
        assertThat(Codec.decodeRequest(CodecTest.body(Codec.encodeRequest(1, req))).request()).isEqualTo(req);
    }

    @Property
    void replicaFetchResponseRoundTrips(@ForAll @Size(max = 5) List<@IntRange(min = 0, max = 20) Integer> epochs,
                                        @ForAll @IntRange(min = 0, max = 4) int nrecords,
                                        @ForAll("blobs") byte[] value) {
        List<EpochBoundary> b = new ArrayList<>();
        for (int i = 0; i < epochs.size(); i++) b.add(new EpochBoundary(epochs.get(i), i * 10L));
        List<FetchedRecord> recs = new ArrayList<>();
        for (int i = 0; i < nrecords; i++) recs.add(new FetchedRecord(i, 100 + i, i % 2 == 0 ? null : new byte[] {1}, value));
        ReplicaFetchResponse resp = new ReplicaFetchResponse(7, 2, b, recs);
        ReplicaFetchResponse got = (ReplicaFetchResponse) assertResponseRoundTrip(resp);
        assertThat(got.boundaries()).isEqualTo(b);
        assertThat(got.highWatermark()).isEqualTo(7);
        assertThat(got.logStartOffset()).isEqualTo(2);
        assertThat(got.records()).hasSize(nrecords);
    }

    @Property
    void offsetForLeaderEpochRoundTrips(@ForAll @IntRange(min = -1, max = 99) int epoch,
                                        @ForAll @IntRange(min = 0, max = 99) int requested,
                                        @ForAll @IntRange(min = -1, max = 100000) int end) {
        OffsetForLeaderEpochRequest req = new OffsetForLeaderEpochRequest("t", 1, epoch, requested);
        assertThat(Codec.decodeRequest(CodecTest.body(Codec.encodeRequest(1, req))).request()).isEqualTo(req);
        OffsetForLeaderEpochResponse resp = new OffsetForLeaderEpochResponse(epoch, end);
        assertThat(assertResponseRoundTrip(resp)).isEqualTo(resp);
    }

    @Test
    void metadataCarriesLeaderIdAndEpoch() {
        MetadataResponse resp = new MetadataResponse(List.of(new TopicMetadata("a", (short) 0, 2,
                List.of(new PartitionMetadata(0, 3, 7), new PartitionMetadata(1, -1, 0)))));
        assertThat(assertResponseRoundTrip(resp)).isEqualTo(resp);
        // single-node convenience form: leader 0, epoch 0
        assertThat(new TopicMetadata("a", (short) 0, 2).partitions())
                .containsExactly(new PartitionMetadata(0, 0, 0), new PartitionMetadata(1, 0, 0));
    }

    @Test
    void newErrorCodesHaveStableNumbersAndRetriability() {
        assertThat(ErrorCode.NOT_LEADER.code()).isEqualTo((short) 17);
        assertThat(ErrorCode.FENCED_LEADER_EPOCH.code()).isEqualTo((short) 18);
        assertThat(ErrorCode.NOT_ENOUGH_REPLICAS.code()).isEqualTo((short) 19);
        assertThat(ErrorCode.LEADER_NOT_AVAILABLE.code()).isEqualTo((short) 20);
        assertThat(ErrorCode.NOT_LEADER.retriable()).isFalse();
        assertThat(ErrorCode.FENCED_LEADER_EPOCH.retriable()).isFalse();
        assertThat(ErrorCode.NOT_ENOUGH_REPLICAS.retriable()).isTrue();
        assertThat(ErrorCode.LEADER_NOT_AVAILABLE.retriable()).isTrue();
        assertThat(ErrorCode.fromCode((short) 18)).isEqualTo(ErrorCode.FENCED_LEADER_EPOCH);
    }

    @Test
    void version1FramesAreRejected() {
        ByteBuffer frame = ByteBuffer.allocate(8).putShort((short) 0).putShort((short) 1).putInt(5).flip();
        assertThatThrownBy(() -> Codec.decodeRequest(frame)).isInstanceOfSatisfying(UnsupportedVersionException.class,
                e -> assertThat(e.correlationId()).isEqualTo(5));
    }

    @Test
    void invalidAcksAndEpochsAreMalformed() {
        ByteBuffer badAcks = CodecTest.body(Codec.encodeRequest(1,
                new ProduceRequest("t", 0, List.of(new ProduceRecord(1, null, new byte[0])), 0, (short) 0)));
        assertThatThrownBy(() -> Codec.decodeRequest(badAcks)).isInstanceOf(MalformedFrameException.class);
        ByteBuffer badEpoch = CodecTest.body(Codec.encodeRequest(1, new FetchRequest("t", 0, 0, 10, -2)));
        assertThatThrownBy(() -> Codec.decodeRequest(badEpoch)).isInstanceOf(MalformedFrameException.class);
        ByteBuffer badReplica = CodecTest.body(Codec.encodeRequest(1, new ReplicaFetchRequest(-1, "t", 0, 0, -1, 0, 10)));
        assertThatThrownBy(() -> Codec.decodeRequest(badReplica)).isInstanceOf(MalformedFrameException.class);
        ByteBuffer badRequested = CodecTest.body(Codec.encodeRequest(1, new OffsetForLeaderEpochRequest("t", 0, 0, -1)));
        assertThatThrownBy(() -> Codec.decodeRequest(badRequested)).isInstanceOf(MalformedFrameException.class);
    }

    @Test
    void oversizedResponseCountsAreMalformed() {
        // ReplicaFetch response claiming a million boundaries in a tiny frame
        ByteBuffer body = ByteBuffer.allocate(4 + 2 + 8 + 8 + 4).putInt(1).putShort((short) 0).putLong(0).putLong(0)
                .putInt(1_000_000).flip();
        assertThatThrownBy(() -> Codec.decodeResponse(ApiKey.REPLICA_FETCH, body)).isInstanceOf(MalformedFrameException.class);
    }
}
