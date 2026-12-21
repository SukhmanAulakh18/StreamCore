package io.github.sukhmanaulakh18.streamcore.loadgen;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LoadGenStalledServerTest {
    @TempDir Path tmp;

    @Test
    void aServerThatAcceptsAndNeverAnswersEndsTheRunWithAFailingReport() throws Exception {
        List<Socket> accepted = Collections.synchronizedList(new ArrayList<>());
        try (ServerSocket silent = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                try {
                    while (true) accepted.add(silent.accept()); // never reads or writes
                } catch (java.io.IOException closed) {
                    // test over
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            Config cfg = Config.parse(new String[] {
                "--host", "127.0.0.1", "--port", String.valueOf(silent.getLocalPort()), "--rate", "4", "--connections", "2",
                "--duration", "2s", "--warmup", "0s", "--read-timeout", "300ms", "--out", tmp.toString()});
            long start = System.nanoTime();
            boolean ok = LoadGen.run(cfg);

            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(25));
            assertThat(ok).isFalse();
            String json = Files.readString(tmp.resolve("summary.json"));
            assertThat(json).contains("\"successes\": 0").doesNotContain("\"errors\": 0");
        } finally {
            synchronized (accepted) {
                for (Socket s : accepted) s.close();
            }
        }
    }
}
