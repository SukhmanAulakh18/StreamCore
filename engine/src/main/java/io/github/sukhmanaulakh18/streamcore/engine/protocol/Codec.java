package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Encoder/decoder for wire protocol v1. See docs/engine/protocol.md. */
public final class Codec {
    public static final short VERSION = 1;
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
            }
            case FetchRequest f -> w.writeString(f.topic()).writeInt32(f.partition())
                    .writeInt64(f.offset()).writeInt32(f.maxBytes());
            case CommitOffsetRequest c -> w.writeString(c.group()).writeString(c.topic())
                    .writeInt32(c.partition()).writeInt64(c.offset());
            case FetchOffsetRequest f -> w.writeString(f.group()).writeString(f.topic()).writeInt32(f.partition());
        }
        return frame(w);
    }

    /**
     * Decodes a request frame body (bytes after the size prefix).
     *
     * @throws UnknownApiException unknown api key
     * @throws UnsupportedVersionException version other than 1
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
                return new ProduceRequest(topic, partition, List.copyOf(recs));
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
                return new FetchRequest(topic, partition, offset, maxBytes);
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
            default:
                throw new MalformedFrameException("unhandled api " + api);
        }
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
                    list.add(new TopicMetadata(in.readString(), in.readInt16(), in.readInt32()));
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
