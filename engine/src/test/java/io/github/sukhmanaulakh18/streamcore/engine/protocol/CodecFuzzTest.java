package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;

/** Decoding arbitrary bytes may only fail with the three protocol exception types. */
class CodecFuzzTest {

    private static final List<byte[]> SAMPLES = samples();

    private static List<byte[]> samples() {
        List<Request> reqs = List.of(
                new HealthRequest(),
                new MetadataRequest(List.of("alpha", "beta")),
                new CreateTopicRequest("orders", 3),
                new ProduceRequest("t", 1, List.of(
                        new ProduceRecord(5, null, new byte[] {1, 2, 3}),
                        new ProduceRecord(6, new byte[] {9}, new byte[0]))),
                new ProduceRequest("t", -1, List.of(new ProduceRecord(5, new byte[] {1}, new byte[] {2}))),
                new FetchRequest("t", 0, 10, 4096),
                new CommitOffsetRequest("g", "t", 2, 7),
                new FetchOffsetRequest("g", "t", 2),
                new ProduceRequest("t", 1, List.of(new ProduceRecord(5, null, new byte[] {1})), 4, ProduceRequest.ACKS_ALL),
                new ReplicaFetchRequest(2, "t", 0, 10, 3, 4, 4096),
                new OffsetForLeaderEpochRequest("t", 0, 4, 3));
        List<byte[]> out = new ArrayList<>();
        for (Request r : reqs) {
            ByteBuffer body = Codec.encodeRequest(42, r).position(4).slice();
            byte[] b = new byte[body.remaining()];
            body.get(b);
            out.add(b);
        }
        return out;
    }

    private static void decodeOrAllowedFailure(byte[] data) {
        try {
            Codec.decodeRequest(ByteBuffer.wrap(data));
        } catch (MalformedFrameException | UnknownApiException | UnsupportedVersionException expected) {
            // allowed outcomes; anything else propagates and fails the property
        }
    }

    @Property(tries = 2000)
    void randomBytesNeverCrashDecoder(@ForAll @Size(max = 300) byte[] data) {
        decodeOrAllowedFailure(data);
    }

    @Property(tries = 2000)
    void mutatedValidRequestsNeverCrashDecoder(
            @ForAll @IntRange(min = 0, max = 10) int sample,
            @ForAll @IntRange(min = 0, max = 10_000) int position,
            @ForAll byte value) {
        byte[] data = SAMPLES.get(sample % SAMPLES.size()).clone();
        data[position % data.length] = value;
        decodeOrAllowedFailure(data);
    }

    @Property(tries = 2000)
    void truncatedValidRequestsNeverCrashDecoder(
            @ForAll @IntRange(min = 0, max = 10) int sample, @ForAll @IntRange(min = 0, max = 10_000) int cut) {
        byte[] full = SAMPLES.get(sample % SAMPLES.size());
        byte[] data = java.util.Arrays.copyOf(full, cut % (full.length + 1));
        decodeOrAllowedFailure(data);
    }
}
