package io.github.sukhmanaulakh18.streamcore.engine.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.engine.broker.Broker;
import io.github.sukhmanaulakh18.streamcore.engine.broker.BrokerConfig;
import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreClient;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreException;
import io.github.sukhmanaulakh18.streamcore.engine.log.FlushPolicy;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.Codec;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ErrorCode;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchedRecord;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FrameIO;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.HealthRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRecord;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class ServerTest {
    private static final Duration T = Duration.ofSeconds(5);

    @TempDir
    Path dir;

    private Broker broker;
    private StreamCoreServer server;

    private static BrokerConfig brokerConfig() {
        LogConfig lc = LogConfig.defaults()
                .withMaxRecordBytes(512)
                .withSegmentBytes(64 * 1024)
                .withFlushPolicy(FlushPolicy.EVERY_APPEND);
        return BrokerConfig.defaults().withLogConfig(lc);
    }

    private static ServerConfig serverConfig() {
        return ServerConfig.defaults().withPort(0).withMaxFetchBytes(32 * 1024).withMaxFrameBytes(128 * 1024);
    }

    private void start(ServerConfig sc) throws IOException {
        broker = Broker.open(dir, brokerConfig());
        server = StreamCoreServer.start(broker, sc);
    }

    @AfterEach
    void tearDown() throws IOException {
        if (server != null) server.shutdown(Duration.ofSeconds(5));
        if (broker != null) broker.close();
    }

    private StreamCoreClient client() throws IOException {
        return StreamCoreClient.connect("127.0.0.1", server.port(), T);
    }

    private Socket raw() throws IOException {
        Socket s = new Socket("127.0.0.1", server.port());
        s.setSoTimeout(2000);
        return s;
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static int[] readCorrAndCode(InputStream in) throws IOException {
        ByteBuffer f = FrameIO.readFrame(in, 1 << 20, 6);
        if (f == null) return null;
        return new int[] {f.getInt(), f.getShort()};
    }

    private static void write(OutputStream out, ByteBuffer frame) throws IOException {
        FrameIO.writeFrame(out, frame);
    }

    private static ByteBuffer rawFrame(int apiKey, int version, int corr) {
        ByteBuffer bb = ByteBuffer.allocate(12);
        bb.putInt(8).putShort((short) apiKey).putShort((short) version).putInt(corr).flip();
        return bb;
    }

    @Test
    void endToEnd() throws Exception {
        start(serverConfig());
        try (StreamCoreClient c = client()) {
            assertThat(c.health().status()).isEqualTo((byte) 1);
            c.createTopic("orders", 3);
            var md = c.metadata(List.of("orders", "nope"));
            assertThat(md.topics()).hasSize(2);
            assertThat(md.topics().get(0).topic()).isEqualTo("orders");
            assertThat(md.topics().get(0).partitionCount()).isEqualTo(3);
            assertThat(md.topics().get(0).errorCode()).isEqualTo(ErrorCode.NONE.code());
            assertThat(md.topics().get(1).errorCode()).isEqualTo(ErrorCode.UNKNOWN_TOPIC.code());
            assertThat(md.topics().get(1).partitionCount()).isZero();
            assertThat(c.metadata(List.of()).topics()).extracting(t -> t.topic()).containsExactly("orders");

            int p = c.produce("orders", -1, b("k1"), b("v0")).partition();
            for (int i = 1; i < 5; i++) assertThat(c.produce("orders", -1, b("k1"), b("v" + i)).partition()).isEqualTo(p);

            long ts = 1_700_000_000_000L;
            ProduceResponse batch = c.produceBatch("orders", 1, List.of(
                    new ProduceRecord(ts, null, b("a")), new ProduceRecord(ts + 1, b("kk"), b("b"))));
            assertThat(batch.partition()).isEqualTo(1);
            long base = batch.baseOffset();
            FetchResponse f = c.fetch("orders", 1, base, 4096);
            assertThat(f.startOffset()).isZero();
            assertThat(f.endOffset()).isEqualTo(base + 2);
            List<FetchedRecord> recs = f.records();
            assertThat(recs).hasSize(2);
            assertThat(recs.get(0).key()).isNull();
            assertThat(recs.get(0).value()).isEqualTo(b("a"));
            assertThat(recs.get(0).timestamp()).isEqualTo(ts);
            assertThat(recs.get(1).key()).isEqualTo(b("kk"));
            assertThat(recs.get(1).value()).isEqualTo(b("b"));
            assertThat(recs.get(1).timestamp()).isEqualTo(ts + 1);

            assertThat(c.fetchOffset("g", "orders", 1).committedOffset()).isEqualTo(-1);
            c.commitOffset("g", "orders", 1, base + 1);
            var fo = c.fetchOffset("g", "orders", 1);
            assertThat(fo.committedOffset()).isEqualTo(base + 1);
            assertThat(fo.lag()).isEqualTo(1);
        }
    }

    @Test
    void singleNodeEpochAcksAndReplicationApis() throws Exception {
        start(serverConfig());
        try (StreamCoreClient c = client()) {
            c.createTopic("e", 1);
            var md = c.metadata(List.of("e")).topics().get(0);
            assertThat(md.partitions()).hasSize(1);
            assertThat(md.partitions().get(0).leaderId()).isZero();
            assertThat(md.partitions().get(0).leaderEpoch()).isZero();
            var rec = List.of(new io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRecord(1, null, b("v")));
            // epoch 0 / unknown and either acks mode work in single-node mode
            assertThat(c.produceBatch("e", 0, rec, 0, (short) 1).baseOffset()).isZero();
            assertThat(c.produceBatch("e", 0, rec, -1, (short) -1).baseOffset()).isEqualTo(1);
            assertThat(c.fetch("e", 0, 0, 1000, 0).records()).hasSize(2);
            expect(ErrorCode.FENCED_LEADER_EPOCH, () -> c.produceBatch("e", 0, rec, 1, (short) 1));
            expect(ErrorCode.FENCED_LEADER_EPOCH, () -> c.fetch("e", 0, 0, 1000, 3));
            expect(ErrorCode.INVALID_REQUEST, () -> c.offsetForLeaderEpoch("e", 0, 0, 0));
            expect(ErrorCode.INVALID_REQUEST, () -> c.replicaFetch(
                    new io.github.sukhmanaulakh18.streamcore.engine.protocol.ReplicaFetchRequest(1, "e", 0, 0, -1, 0, 100)));
            assertThat(c.health().status()).isEqualTo((byte) 1); // connection survives
        }
    }

    private static void expect(ErrorCode code, ThrowingRunnable r) {
        assertThatThrownBy(r::run).isInstanceOf(StreamCoreException.class)
                .satisfies(e -> assertThat(((StreamCoreException) e).code()).isEqualTo(code));
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    @Test
    void errorCodesOverTheWireAndClientKeepsWorking() throws Exception {
        start(serverConfig());
        try (StreamCoreClient c = client()) {
            c.createTopic("orders", 2);
            expect(ErrorCode.UNKNOWN_TOPIC, () -> c.produce("nope", -1, null, b("v")));
            c.health();
            expect(ErrorCode.INVALID_PARTITION, () -> c.produce("orders", 9, null, b("v")));
            c.health();
            expect(ErrorCode.TOPIC_EXISTS, () -> c.createTopic("orders", 2));
            c.health();
            expect(ErrorCode.INVALID_NAME, () -> c.createTopic("__x", 1));
            c.health();
            expect(ErrorCode.OFFSET_OUT_OF_RANGE, () -> c.fetch("orders", 0, 1000, 1024));
            c.health();
            expect(ErrorCode.INVALID_OFFSET, () -> c.commitOffset("g", "orders", 0, 5));
            c.health();
            expect(ErrorCode.RECORD_TOO_LARGE, () -> c.produce("orders", -1, null, new byte[600]));
            assertThat(c.health().status()).isEqualTo((byte) 1);
            assertThat(c.produce("orders", 0, null, b("ok")).baseOffset()).isZero();
        }
    }

    @Test
    void unknownApiAndUnsupportedVersionKeepTheConnection() throws Exception {
        start(serverConfig());
        try (Socket s = raw()) {
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            write(out, rawFrame(99, 1, 4242));
            assertThat(readCorrAndCode(in)).containsExactly(4242, ErrorCode.UNKNOWN_API.code());
            write(out, rawFrame(0, 1, 4243));
            assertThat(readCorrAndCode(in)).containsExactly(4243, ErrorCode.UNSUPPORTED_VERSION.code());
            write(out, Codec.encodeRequest(7, new HealthRequest()));
            assertThat(readCorrAndCode(in)).containsExactly(7, ErrorCode.NONE.code());
        }
    }

    @Test
    void oversizedFrameGetsErrorThenClose() throws Exception {
        ServerConfig sc = serverConfig();
        start(sc);
        try (Socket s = raw()) {
            OutputStream out = s.getOutputStream();
            out.write(ByteBuffer.allocate(4).putInt(sc.maxFrameBytes() + 1).array());
            out.flush();
            assertThat(readCorrAndCode(s.getInputStream())).containsExactly(-1, ErrorCode.FRAME_TOO_LARGE.code());
            assertThat(s.getInputStream().read()).isEqualTo(-1);
        }
        try (StreamCoreClient c = client()) {
            assertThat(c.health().status()).isEqualTo((byte) 1);
        }
    }

    @Test
    void garbageNeverHangsTheServer() throws Exception {
        start(serverConfig());
        Random rnd = new Random(42);
        for (int i = 0; i < 200; i++) {
            int len = 8 + rnd.nextInt(200);
            byte[] body = new byte[len];
            rnd.nextBytes(body);
            try (Socket s = raw()) {
                ByteBuffer bb = ByteBuffer.allocate(4 + len);
                bb.putInt(len).put(body);
                s.getOutputStream().write(bb.array());
                s.getOutputStream().flush();
                try {
                    readCorrAndCode(s.getInputStream()); // an error response or a close, both are fine
                } catch (SocketTimeoutException e) {
                    throw new AssertionError("server hung on garbage frame " + i, e);
                } catch (IOException e) {
                    // connection reset or truncated: the server closed it
                }
            }
        }
        try (StreamCoreClient c = client()) {
            assertThat(c.health().status()).isEqualTo((byte) 1);
        }
    }

    @Test
    void connectionLimit() throws Exception {
        start(serverConfig().withMaxConnections(2));
        StreamCoreClient c1 = client();
        StreamCoreClient c2 = client();
        c1.health();
        c2.health();
        try (Socket s = raw()) {
            int r;
            try {
                r = s.getInputStream().read();
            } catch (IOException e) {
                r = -1; // reset also means the server closed it
            }
            assertThat(r).isEqualTo(-1);
        }
        assertThat(server.rejectedConnections()).isGreaterThanOrEqualTo(1);
        c1.close();
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        boolean ok = false;
        while (!ok && System.nanoTime() < deadline) {
            try (StreamCoreClient c3 = client()) {
                ok = c3.health().status() == 1;
            } catch (IOException e) {
                Thread.sleep(50);
            }
        }
        assertThat(ok).isTrue();
        c2.close();
    }

    @Test
    void idleTimeoutClosesConnection() throws Exception {
        start(serverConfig().withIdleTimeout(Duration.ofMillis(300)));
        try (Socket s = raw()) {
            long t0 = System.nanoTime();
            int r;
            try {
                r = s.getInputStream().read();
            } catch (IOException e) {
                r = -1;
            }
            assertThat(r).isEqualTo(-1);
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(2));
        }
    }

    @Test
    void concurrentProducersKeepPerClientOrderWithinPartition() throws Exception {
        start(serverConfig());
        try (StreamCoreClient admin = client()) {
            admin.createTopic("t", 4);
        }
        int clients = 8;
        int each = 200;
        List<Thread> threads = new ArrayList<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int i = 0; i < clients; i++) {
            int ci = i;
            Thread th = new Thread(() -> {
                try (StreamCoreClient c = client()) {
                    for (int j = 0; j < each; j++) {
                        c.produce("t", -1, b("c" + ci + "-" + j), b(ci + ":" + j));
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                }
            });
            threads.add(th);
            th.start();
        }
        for (Thread th : threads) th.join();
        assertThat(failure.get()).isNull();

        long total = 0;
        for (int p = 0; p < 4; p++) total += broker.endOffset(new TopicPartition("t", p));
        assertThat(total).isEqualTo((long) clients * each);

        try (StreamCoreClient c = client()) {
            for (int p = 0; p < 4; p++) {
                Map<Integer, Integer> last = new HashMap<>();
                long off = 0;
                while (true) {
                    FetchResponse f = c.fetch("t", p, off, 16 * 1024);
                    if (f.records().isEmpty()) break;
                    for (FetchedRecord r : f.records()) {
                        String[] parts = new String(r.value(), StandardCharsets.UTF_8).split(":");
                        int client = Integer.parseInt(parts[0]);
                        int seq = Integer.parseInt(parts[1]);
                        assertThat(seq).isGreaterThan(last.getOrDefault(client, -1));
                        last.put(client, seq);
                        off = r.offset() + 1;
                    }
                }
            }
        }
    }

    private record Ack(int partition, long offset, String value) {}

    @Test
    void gracefulShutdownLosesNoAcknowledgedRecord() throws Exception {
        start(serverConfig());
        try (StreamCoreClient c = client()) {
            c.createTopic("t", 2);
        }
        List<Ack> acks = new CopyOnWriteArrayList<>();
        AtomicBoolean stopped = new AtomicBoolean();
        AtomicReference<Throwable> end = new AtomicReference<>();
        Thread producer = new Thread(() -> {
            try (StreamCoreClient c = client()) {
                for (int i = 0; ; i++) {
                    String v = "v" + i;
                    ProduceResponse r = c.produce("t", -1, null, b(v));
                    acks.add(new Ack(r.partition(), r.baseOffset(), v));
                }
            } catch (Throwable e) {
                end.set(e);
            } finally {
                stopped.set(true);
            }
        });
        producer.start();
        while (acks.size() < 100 && !stopped.get()) Thread.sleep(5);
        long t0 = System.nanoTime();
        server.shutdown(Duration.ofSeconds(5));
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(5));
        producer.join(10_000);
        assertThat(stopped.get()).isTrue();
        Throwable t = end.get();
        assertThat(t).isNotNull();
        if (t instanceof StreamCoreException e) {
            assertThat(e.code()).isEqualTo(ErrorCode.SHUTTING_DOWN);
        } else {
            assertThat(t).isInstanceOf(IOException.class);
        }
        assertThat(acks.size()).isGreaterThanOrEqualTo(100);

        broker.close();
        broker = Broker.open(dir, brokerConfig());
        for (Ack a : acks) {
            List<Record> rs = broker.fetch("t", a.partition(), a.offset(), 4096);
            assertThat(rs).isNotEmpty();
            assertThat(rs.get(0).offset()).isEqualTo(a.offset());
            assertThat(new String(rs.get(0).value(), StandardCharsets.UTF_8)).isEqualTo(a.value());
        }

        try (StreamCoreClient late = client()) {
            late.health();
            throw new AssertionError("server still serving after shutdown");
        } catch (ConnectException | StreamCoreException e) {
            // refused or answered SHUTTING_DOWN
        } catch (IOException e) {
            // closed
        }
    }

    @Test
    void shutdownWithIdleClientIsPrompt() throws Exception {
        start(serverConfig());
        try (StreamCoreClient c = client()) {
            c.health();
            long t0 = System.nanoTime();
            server.shutdown(Duration.ofSeconds(5));
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(2));
            assertThat(server.activeConnections()).isZero();
        }
    }
}
