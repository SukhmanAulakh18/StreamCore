package io.github.sukhmanaulakh18.streamcore.engine.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.engine.broker.Broker;
import io.github.sukhmanaulakh18.streamcore.engine.broker.BrokerConfig;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreClient;
import io.github.sukhmanaulakh18.streamcore.engine.log.FlushPolicy;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.Codec;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FrameIO;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Regression tests for audit finding #20: slow, stalled and fd-exhausting clients. */
@Timeout(60)
class ServerHardeningTest {

    @TempDir
    Path dir;

    private Broker broker;
    private StreamCoreServer server;

    @AfterEach
    void tearDown() throws IOException {
        if (server != null) server.shutdown(Duration.ofSeconds(5));
        if (broker != null) broker.close();
    }

    private void start(ServerConfig sc) throws IOException {
        LogConfig lc = LogConfig.defaults().withFlushPolicy(FlushPolicy.OS_PAGE_CACHE);
        broker = Broker.open(dir, BrokerConfig.defaults().withLogConfig(lc));
        server = StreamCoreServer.start(broker, sc);
    }

    @Test
    void clientTricklingOneByteAtATimeIsClosedAtTheFrameDeadline() throws Exception {
        start(ServerConfig.defaults().withPort(0).withFrameTimeout(Duration.ofMillis(500)));
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            OutputStream out = s.getOutputStream();
            // A frame header announcing 100 bytes, then the body one byte every 100 ms.
            byte[] hdr = {0, 0, 0, 100};
            long end = System.nanoTime() + Duration.ofMillis(1500).toNanos();
            int i = 0;
            try {
                while (System.nanoTime() < end) {
                    out.write(i < 4 ? hdr[i] : 0);
                    out.flush();
                    i++;
                    Thread.sleep(100);
                }
            } catch (IOException closedByServer) {
                // fine: the server already hung up
            }
            s.setSoTimeout(1500);
            int r;
            try {
                r = s.getInputStream().read();
            } catch (SocketTimeoutException e) {
                throw new AssertionError("connection is still open after the frame deadline", e);
            } catch (IOException reset) {
                r = -1;
            }
            assertThat(r).isEqualTo(-1);
        }
    }

    @Test
    void clientThatStopsReadingIsClosedAtTheWriteDeadline() throws Exception {
        start(ServerConfig.defaults().withPort(0).withWriteTimeout(Duration.ofMillis(500)));
        try (StreamCoreClient c = StreamCoreClient.connect("127.0.0.1", server.port(), Duration.ofSeconds(5))) {
            c.createTopic("t", 1);
            byte[] value = new byte[64 * 1024];
            for (int i = 0; i < 40; i++) c.produce("t", 0, null, value);
        }
        Socket s = new Socket();
        s.setReceiveBufferSize(4096);
        s.connect(new java.net.InetSocketAddress("127.0.0.1", server.port()));
        try (s) {
            OutputStream out = s.getOutputStream();
            // About 1 MiB of response per request, never read: the server's write blocks once the buffers fill.
            for (int i = 0; i < 200; i++) {
                FrameIO.writeFrame(out, Codec.encodeRequest(i, new FetchRequest("t", 0, 0, 1 << 20)));
            }
            long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (server.activeConnections() > 0 && System.nanoTime() < end) Thread.sleep(50);
            assertThat(server.activeConnections()).as("stalled connection must be closed by the server").isZero();
        }
    }

    @Test
    void acceptorBacksOffInsteadOfSpinningWhenAcceptFails() throws Exception {
        broker = Broker.open(dir, BrokerConfig.defaults());
        AtomicInteger calls = new AtomicInteger();
        server = StreamCoreServer.start(broker, ServerConfig.defaults().withPort(0), null, ss -> {
            calls.incrementAndGet();
            throw new IOException("Too many open files");
        });
        Thread.sleep(500);
        assertThat(calls.get()).as("accept calls in 500 ms").isBetween(1, 15);
    }
}
