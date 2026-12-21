package io.github.sukhmanaulakh18.streamcore.engine.client;

import io.github.sukhmanaulakh18.streamcore.engine.protocol.Codec;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.CommitOffsetRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.CommitOffsetResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.CreateTopicRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.CreateTopicResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.DecodedResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ErrorCode;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchOffsetRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchOffsetResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FrameIO;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.HealthRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.HealthResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.MalformedFrameException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.MetadataRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.MetadataResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.OffsetForLeaderEpochRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.OffsetForLeaderEpochResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRecord;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ReplicaFetchRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ReplicaFetchResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.Request;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.Response;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;

/**
 * Blocking client for wire protocol v2. One request in flight at a time; methods are synchronized.
 * Transport problems throw {@link IOException}; error responses throw {@link StreamCoreException}.
 */
public final class StreamCoreClient implements Closeable {
    private static final int MAX_FRAME_BYTES = 4 << 20;
    private static final int MIN_RESPONSE_FRAME_BYTES = 6; // correlation id + error code

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private int nextCorrelationId = 1;

    private StreamCoreClient(Socket socket) throws IOException {
        this.socket = socket;
        this.in = new BufferedInputStream(socket.getInputStream());
        this.out = new BufferedOutputStream(socket.getOutputStream());
    }

    public static StreamCoreClient connect(String host, int port, Duration timeout) throws IOException {
        int ms = (int) Math.min(Integer.MAX_VALUE, timeout.toMillis());
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), ms);
            s.setSoTimeout(ms);
            s.setTcpNoDelay(true);
            return new StreamCoreClient(s);
        } catch (IOException | RuntimeException e) {
            s.close();
            throw e;
        }
    }

    public synchronized HealthResponse health() throws IOException {
        return call(new HealthRequest(), HealthResponse.class);
    }

    public synchronized MetadataResponse metadata(List<String> topics) throws IOException {
        return call(new MetadataRequest(List.copyOf(topics)), MetadataResponse.class);
    }

    public synchronized void createTopic(String topic, int partitions) throws IOException {
        call(new CreateTopicRequest(topic, partitions), CreateTopicResponse.class);
    }

    public synchronized ProduceResponse produce(String topic, int partition, byte[] key, byte[] value)
            throws IOException {
        return call(
                new ProduceRequest(topic, partition, List.of(new ProduceRecord(System.currentTimeMillis(), key, value))),
                ProduceResponse.class);
    }

    public synchronized ProduceResponse produceBatch(String topic, int partition, List<ProduceRecord> records)
            throws IOException {
        return call(new ProduceRequest(topic, partition, List.copyOf(records)), ProduceResponse.class);
    }

    public synchronized FetchResponse fetch(String topic, int partition, long offset, int maxBytes)
            throws IOException {
        return call(new FetchRequest(topic, partition, offset, maxBytes), FetchResponse.class);
    }

    /** Produce with an explicit leader epoch (-1 unknown) and acks (ACKS_LEADER or ACKS_ALL on ProduceRequest). */
    public synchronized ProduceResponse produceBatch(String topic, int partition, List<ProduceRecord> records,
                                                     int leaderEpoch, short acks) throws IOException {
        return call(new ProduceRequest(topic, partition, List.copyOf(records), leaderEpoch, acks), ProduceResponse.class);
    }

    public synchronized FetchResponse fetch(String topic, int partition, long offset, int maxBytes, int leaderEpoch)
            throws IOException {
        return call(new FetchRequest(topic, partition, offset, maxBytes, leaderEpoch), FetchResponse.class);
    }

    public synchronized ReplicaFetchResponse replicaFetch(ReplicaFetchRequest request) throws IOException {
        return call(request, ReplicaFetchResponse.class);
    }

    public synchronized OffsetForLeaderEpochResponse offsetForLeaderEpoch(String topic, int partition,
                                                                          int leaderEpoch, int requestedEpoch)
            throws IOException {
        return call(new OffsetForLeaderEpochRequest(topic, partition, leaderEpoch, requestedEpoch),
                OffsetForLeaderEpochResponse.class);
    }

    public synchronized void commitOffset(String group, String topic, int partition, long offset)
            throws IOException {
        call(new CommitOffsetRequest(group, topic, partition, offset), CommitOffsetResponse.class);
    }

    public synchronized FetchOffsetResponse fetchOffset(String group, String topic, int partition)
            throws IOException {
        return call(new FetchOffsetRequest(group, topic, partition), FetchOffsetResponse.class);
    }

    private <T extends Response> T call(Request req, Class<T> type) throws IOException {
        int id = nextCorrelationId++;
        DecodedResponse d;
        try {
            FrameIO.writeFrame(out, Codec.encodeRequest(id, req));
            ByteBuffer frame = FrameIO.readFrame(in, MAX_FRAME_BYTES, MIN_RESPONSE_FRAME_BYTES);
            if (frame == null) {
                close();
                throw new IOException("connection closed by server");
            }
            d = Codec.decodeResponse(req.apiKey(), frame);
        } catch (MalformedFrameException e) {
            close();
            throw new IOException("malformed response: " + e.getMessage(), e);
        } catch (IOException e) {
            close();
            throw e;
        }
        if (d.correlationId() != id) {
            close();
            // An error with id -1 comes from a server that could not parse our frame; still report it.
            if (d.correlationId() == -1 && d.errorCode() != ErrorCode.NONE) {
                throw new StreamCoreException(d.errorCode(), d.message());
            }
            throw new IOException("protocol desync");
        }
        if (d.errorCode() != ErrorCode.NONE) {
            throw new StreamCoreException(d.errorCode(), d.message());
        }
        return type.cast(d.response());
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
