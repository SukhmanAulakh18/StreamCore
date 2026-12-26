package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import io.github.sukhmanaulakh18.streamcore.engine.testing.Seeds;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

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

    @Test
    void randomBytesNeverCrashDecoder() {
        Seeds.check(201, 2000, r -> decodeOrAllowedFailure(Seeds.bytes(r, 300)));
        decodeOrAllowedFailure(new byte[0]);
        for (int fill : new int[] {Byte.MIN_VALUE, -1, 0, 1, Byte.MAX_VALUE}) {
            for (int length : new int[] {1, 2, 4, 8, 300}) {
                byte[] data = new byte[length];
                Arrays.fill(data, (byte) fill);
                decodeOrAllowedFailure(data);
            }
        }
    }

    @Test
    void mutatedValidRequestsNeverCrashDecoder() {
        Seeds.check(202, 2000, r -> decodeMutated(SAMPLES.get(Seeds.intIn(r, 0, 10) % SAMPLES.size()),
                Seeds.intIn(r, 0, 10_000), (byte) Seeds.intIn(r, Byte.MIN_VALUE, Byte.MAX_VALUE)));
        for (byte[] sample : SAMPLES) {
            for (int position = 0; position < sample.length; position++) {
                for (int value : new int[] {Byte.MIN_VALUE, -1, 0, 1, Byte.MAX_VALUE}) {
                    decodeMutated(sample, position, (byte) value);
                }
            }
        }
    }

    private static void decodeMutated(byte[] sample, int position, byte value) {
        byte[] data = sample.clone();
        data[position % data.length] = value;
        decodeOrAllowedFailure(data);
    }

    @Test
    void truncatedValidRequestsNeverCrashDecoder() {
        Seeds.check(203, 2000, r -> decodeTruncated(
                SAMPLES.get(Seeds.intIn(r, 0, 10) % SAMPLES.size()), Seeds.intIn(r, 0, 10_000)));
        for (byte[] full : SAMPLES) {
            for (int cut = 0; cut <= full.length; cut++) decodeTruncated(full, cut);
        }
    }

    private static void decodeTruncated(byte[] full, int cut) {
        decodeOrAllowedFailure(Arrays.copyOf(full, cut % (full.length + 1)));
    }
}
