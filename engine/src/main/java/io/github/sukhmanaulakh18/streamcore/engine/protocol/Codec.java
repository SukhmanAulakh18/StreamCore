package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Encoder/decoder for wire protocol v2. See docs/engine/protocol.md. */
public final class Codec {
    public static final short VERSION = 2;
    public static final int MAX_ERROR_MESSAGE_BYTES = 1024;

    private Codec() {}

    // ---- requests ----

    /** Encodes a full request frame including the int32 size prefix. */
    public static ByteBuffer encodeRequest(int correlationId, Request r) {
        ProtocolWriter w = new ProtocolWriter();
        w.writeInt16(r.apiKey().code()).writeInt16(VERSION).writeInt32(correlationId);
        switch (r) {
            case HealthRequest h -> { }
            case MetadataRequest m -> {
                w.writeInt32(m.topics().size());
                m.topics().forEach(w::writeString);
            }
            case CreateTopicRequest c -> w.writeString(c.topic()).writeInt32(c.partitions());
            case ProduceRequest p -> {
                w.writeString(p.topic()).writeInt32(p.partition()).writeInt32(p.records().size());
                for (ProduceRecord rec : p.records()) {
                    w.writeInt64(rec.timestamp()).writeNullableBytes(rec.key()).writeBytes(rec.value());
                }
                w.writeInt32(p.leaderEpoch()).writeInt16(p.acks());
            }
            case FetchRequest f -> w.writeString(f.topic()).writeInt32(f.partition())
                    .writeInt64(f.offset()).writeInt32(f.maxBytes()).writeInt32(f.leaderEpoch());
            case CommitOffsetRequest c -> w.writeString(c.group()).writeString(c.topic())
                    .writeInt32(c.partition()).writeInt64(c.offset());
            case FetchOffsetRequest f -> w.writeString(f.group()).writeString(f.topic()).writeInt32(f.partition());
            case ReplicaFetchRequest rf -> w.writeInt32(rf.replicaId()).writeString(rf.topic()).writeInt32(rf.partition())
                    .writeInt64(rf.fetchOffset()).writeInt32(rf.lastFetchedEpoch()).writeInt32(rf.leaderEpoch())
                    .writeInt32(rf.maxBytes());
            case OffsetForLeaderEpochRequest o -> w.writeString(o.topic()).writeInt32(o.partition())
                    .writeInt32(o.leaderEpoch()).writeInt32(o.requestedEpoch());
        }
        return frame(w);
    }

    /**
     * Decodes a request frame body (bytes after the size prefix).
     *
     * @throws UnknownApiException unknown api key
     * @throws UnsupportedVersionException version other than {@link #VERSION}
     * @throws MalformedFrameException anything else wrong with the frame
     */
    public static DecodedRequest decodeRequest(ByteBuffer frameBody) {
        ProtocolReader in = new ProtocolReader(frameBody);
        short apiCode = in.readInt16();
        short version = in.readInt16();
        int corr = in.readInt32();
        ApiKey api = ApiKey.fromCode(apiCode);
        if (api == null) {
            throw new UnknownApiException(apiCode, corr);
        }
        if (version != VERSION) {
            throw new UnsupportedVersionException(version, corr);
        }
        try {
            Request req = readRequestBody(api, in);
            in.expectEnd();
            return new DecodedRequest(new RequestHeader(api, version, corr), req);
        } catch (MalformedFrameException e) {
            throw e.withCorrelationId(corr);
        }
    }

    private static Request readRequestBody(ApiKey api, ProtocolReader in) {
        switch (api) {
            case HEALTH:
                return new HealthRequest();
            case METADATA: {
                int n = in.readArrayCount(2);
                List<String> topics = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    topics.add(in.readString());
                }
                return new MetadataRequest(List.copyOf(topics));
            }
            case CREATE_TOPIC:
                return new CreateTopicRequest(in.readString(), in.readInt32());
            case PRODUCE: {
                String topic = in.readString();
                int partition = in.readInt32();
                if (partition < -1) {
                    throw new MalformedFrameException("invalid partition " + partition);
                }
                int n = in.readArrayCount(16);
                if (n < 1) {
                    throw new MalformedFrameException("produce needs at least one record");
                }
                if (partition == -1 && n != 1) {
                    throw new MalformedFrameException("partition -1 requires exactly one record");
                }
                List<ProduceRecord> recs = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    long ts = in.readInt64();
                    byte[] key = in.readNullableBytes();
                    byte[] value = in.readBytes();
                    recs.add(new ProduceRecord(ts, key, value));
                }
                int epoch = readEpoch(in);
                short acks = in.readInt16();
                if (acks != ProduceRequest.ACKS_LEADER && acks != ProduceRequest.ACKS_ALL) {
                    throw new MalformedFrameException("invalid acks " + acks);
                }
                return new ProduceRequest(topic, partition, List.copyOf(recs), epoch, acks);
            }
            case FETCH: {
                String topic = in.readString();
                int partition = in.readInt32();
                long offset = in.readInt64();
                int maxBytes = in.readInt32();
                requirePartition(partition);
                if (maxBytes < 1) {
                    throw new MalformedFrameException("maxBytes must be >= 1");
                }
                return new FetchRequest(topic, partition, offset, maxBytes, readEpoch(in));
            }
            case COMMIT_OFFSET: {
                String group = in.readString();
                String topic = in.readString();
                int partition = in.readInt32();
                long offset = in.readInt64();
                requirePartition(partition);
                return new CommitOffsetRequest(group, topic, partition, offset);
            }
            case FETCH_OFFSET: {
                String group = in.readString();
                String topic = in.readString();
                int partition = in.readInt32();
                requirePartition(partition);
                return new FetchOffsetRequest(group, topic, partition);
            }
            case REPLICA_FETCH: {
                int replicaId = in.readInt32();
                String topic = in.readString();
                int partition = in.readInt32();
                long fetchOffset = in.readInt64();
                int lastFetched = readEpoch(in);
                int leaderEpoch = readEpoch(in);
                int maxBytes = in.readInt32();
                requirePartition(partition);
                if (replicaId < 0) throw new MalformedFrameException("invalid replicaId " + replicaId);
                if (fetchOffset < 0) throw new MalformedFrameException("invalid fetchOffset " + fetchOffset);
                if (maxBytes < 1) throw new MalformedFrameException("maxBytes must be >= 1");
                return new ReplicaFetchRequest(replicaId, topic, partition, fetchOffset, lastFetched, leaderEpoch, maxBytes);
            }
            case OFFSET_FOR_LEADER_EPOCH: {
                String topic = in.readString();
                int partition = in.readInt32();
                int leaderEpoch = readEpoch(in);
                int requested = in.readInt32();
                requirePartition(partition);
                if (requested < 0) throw new MalformedFrameException("invalid requestedEpoch " + requested);
                return new OffsetForLeaderEpochRequest(topic, partition, leaderEpoch, requested);
            }
            default:
                throw new MalformedFrameException("unhandled api " + api);
        }
    }

    /** A leader epoch field: -1 means unknown, anything below is malformed. */
    private static int readEpoch(ProtocolReader in) {
        int e = in.readInt32();
        if (e < -1) throw new MalformedFrameException("invalid epoch " + e);
        return e;
    }

    private static void requirePartition(int partition) {
        if (partition < 0) {
            throw new MalformedFrameException("invalid partition " + partition);
        }
    }

    // ---- responses ----

    /** Encodes a successful response frame including the int32 size prefix. */
    public static ByteBuffer encodeResponse(int correlationId, Response r) {
        ProtocolWriter w = new ProtocolWriter();
        w.writeInt32(correlationId).writeInt16(ErrorCode.NONE.code());
        switch (r) {
            case HealthResponse h -> w.writeInt8(h.status());
            case MetadataResponse m -> {
                w.writeInt32(m.topics().size());
                for (TopicMetadata t : m.topics()) {
                    w.writeString(t.topic()).writeInt16(t.errorCode()).writeInt32(t.partitionCount());
                    w.writeInt32(t.partitions().size());
                    for (PartitionMetadata pm : t.partitions()) {
                        w.writeInt32(pm.partition()).writeInt32(pm.leaderId()).writeInt32(pm.leaderEpoch());
                    }
                }
            }
            case CreateTopicResponse c -> { }
            case ProduceResponse p -> w.writeInt32(p.partition()).writeInt64(p.baseOffset());
            case FetchResponse f -> {
                w.writeInt64(f.startOffset()).writeInt64(f.endOffset()).writeInt32(f.records().size());
                for (FetchedRecord rec : f.records()) {
                    w.writeInt64(rec.offset()).writeInt64(rec.timestamp())
                            .writeNullableBytes(rec.key()).writeBytes(rec.value());
                }
            }
            case CommitOffsetResponse c -> { }
            case FetchOffsetResponse f -> w.writeInt64(f.committedOffset()).writeInt64(f.lag());
            case ReplicaFetchResponse rr -> {
                w.writeInt64(rr.highWatermark()).writeInt64(rr.logStartOffset()).writeInt32(rr.boundaries().size());
                for (EpochBoundary b : rr.boundaries()) w.writeInt32(b.epoch()).writeInt64(b.firstOffset());
                w.writeInt32(rr.records().size());
                for (FetchedRecord rec : rr.records()) {
                    w.writeInt64(rec.offset()).writeInt64(rec.timestamp())
                            .writeNullableBytes(rec.key()).writeBytes(rec.value());
                }
            }
            case OffsetForLeaderEpochResponse o -> w.writeInt32(o.epoch()).writeInt64(o.endOffset());
        }
        return frame(w);
    }

    /** Encodes an error response. The message is truncated to 1024 UTF-8 bytes at a character boundary. */
    public static ByteBuffer encodeError(int correlationId, ErrorCode code, String message) {
        byte[] b = (message == null ? "" : message).getBytes(StandardCharsets.UTF_8);
        if (b.length > MAX_ERROR_MESSAGE_BYTES) {
            int n = MAX_ERROR_MESSAGE_BYTES;
            while (n > 0 && (b[n] & 0xC0) == 0x80) {
                n--;
            }
            b = Arrays.copyOf(b, n);
        }
        ProtocolWriter w = new ProtocolWriter();
        w.writeInt32(correlationId).writeInt16(code.code()).writeStringBytes(b);
        return frame(w);
    }

    /** Decodes a response frame body (bytes after the size prefix) for the given api. */
    public static DecodedResponse decodeResponse(ApiKey expectedApi, ByteBuffer frameBody) {
        ProtocolReader in = new ProtocolReader(frameBody);
        int corr = in.readInt32();
        ErrorCode code = ErrorCode.fromCode(in.readInt16());
        try {
            if (code != ErrorCode.NONE) {
                String msg = in.readString();
                in.expectEnd();
                return new DecodedResponse(corr, code, msg, null);
            }
            Response resp = readResponseBody(expectedApi, in);
            in.expectEnd();
            return new DecodedResponse(corr, code, null, resp);
        } catch (MalformedFrameException e) {
            throw e.withCorrelationId(corr);
        }
    }

    private static Response readResponseBody(ApiKey api, ProtocolReader in) {
        switch (api) {
            case HEALTH:
                return new HealthResponse(in.readInt8());
            case METADATA: {
                int n = in.readArrayCount(8);
                List<TopicMetadata> list = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    String topic = in.readString();
                    short err = in.readInt16();
                    int count = in.readInt32();
                    int pn = in.readArrayCount(12);
                    List<PartitionMetadata> parts = new ArrayList<>(pn);
                    for (int j = 0; j < pn; j++) {
                        parts.add(new PartitionMetadata(in.readInt32(), in.readInt32(), in.readInt32()));
                    }
                    list.add(new TopicMetadata(topic, err, count, List.copyOf(parts)));
                }
                return new MetadataResponse(List.copyOf(list));
            }
            case CREATE_TOPIC:
                return new CreateTopicResponse();
            case PRODUCE:
                return new ProduceResponse(in.readInt32(), in.readInt64());
            case FETCH: {
                long start = in.readInt64();
                long end = in.readInt64();
                int n = in.readArrayCount(24);
                List<FetchedRecord> list = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    long off = in.readInt64();
                    long ts = in.readInt64();
                    byte[] key = in.readNullableBytes();
                    byte[] value = in.readBytes();
                    list.add(new FetchedRecord(off, ts, key, value));
                }
                return new FetchResponse(start, end, List.copyOf(list));
            }
            case COMMIT_OFFSET:
                return new CommitOffsetResponse();
            case FETCH_OFFSET:
                return new FetchOffsetResponse(in.readInt64(), in.readInt64());
            case REPLICA_FETCH: {
                long hw = in.readInt64();
                long logStart = in.readInt64();
                int nb = in.readArrayCount(12);
                List<EpochBoundary> bounds = new ArrayList<>(nb);
                for (int i = 0; i < nb; i++) bounds.add(new EpochBoundary(in.readInt32(), in.readInt64()));
                int n = in.readArrayCount(24);
                List<FetchedRecord> list = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    long off = in.readInt64();
                    long ts = in.readInt64();
                    byte[] key = in.readNullableBytes();
                    byte[] value = in.readBytes();
                    list.add(new FetchedRecord(off, ts, key, value));
                }
                return new ReplicaFetchResponse(hw, logStart, List.copyOf(bounds), List.copyOf(list));
            }
            case OFFSET_FOR_LEADER_EPOCH:
                return new OffsetForLeaderEpochResponse(in.readInt32(), in.readInt64());
            default:
                throw new MalformedFrameException("unhandled api " + api);
        }
    }

    private static ByteBuffer frame(ProtocolWriter body) {
        ByteBuffer b = body.toByteBuffer();
        ByteBuffer out = ByteBuffer.allocate(4 + b.remaining()).order(ByteOrder.BIG_ENDIAN);
        out.putInt(b.remaining()).put(b).flip();
        return out;
    }
}
