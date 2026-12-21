package io.github.sukhmanaulakh18.streamcore.loadgen;

import io.github.sukhmanaulakh18.streamcore.engine.broker.Broker;
import io.github.sukhmanaulakh18.streamcore.engine.broker.BrokerConfig;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreClient;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreException;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ErrorCode;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRecord;
import io.github.sukhmanaulakh18.streamcore.engine.server.ServerConfig;
import io.github.sukhmanaulakh18.streamcore.engine.server.StreamCoreServer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Open-loop load generator for the experimental StreamCore engine server. With {@code --embedded-server} the server
 * runs in this JVM (convenient for tests and CI smoke runs; client and server then share heap, GC and CPU, so such
 * numbers are not representative). For measurements start the server as a separate process.
 */
public final class LoadGen {
    private LoadGen() {}

    public static void main(String[] args) throws Exception {
        Config cfg;
        try {
            cfg = Config.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("error: " + e.getMessage());
            System.err.println(Config.USAGE);
            System.exit(2);
            return;
        }
        System.exit(run(cfg) ? 0 : 1);
    }

    /** Runs one load test and writes the output files. Returns false when no request succeeded or the error rate exceeds {@code --max-error-rate}. */
    public static boolean run(Config cfg) throws Exception {
        Files.createDirectories(cfg.out());
        Broker broker = null;
        StreamCoreServer server = null;
        Config effective = cfg;
        String serverDesc = "external process at " + cfg.host() + ":" + cfg.port();
        try {
            if (cfg.embeddedDataDir() != null) {
                Files.createDirectories(cfg.embeddedDataDir());
                BrokerConfig bc = BrokerConfig.defaults()
                        .withLogConfig(LogConfig.defaults().withFlushPolicy(cfg.flushPolicy()));
                broker = Broker.open(cfg.embeddedDataDir(), bc);
                server = StreamCoreServer.start(broker, ServerConfig.defaults().withHost("127.0.0.1").withPort(0));
                effective = new Config(server.host(), server.port(), cfg.topic(), cfg.partitions(), cfg.workload(), cfg.rate(),
                        cfg.connections(), cfg.recordBytes(), cfg.batch(), cfg.duration(), cfg.warmup(), cfg.out(),
                        cfg.createTopic(), cfg.embeddedDataDir(), cfg.flushPolicy(), cfg.prefill(),
                        cfg.readTimeout(), cfg.maxErrorRate());
                serverDesc = "embedded in the load generator JVM (shares CPU, heap and GC with the client)";
            }
            setup(effective);
            String env = Report.environmentJson(cfg.embeddedDataDir() != null ? cfg.embeddedDataDir() : cfg.out());

            Ops[] ops = new Ops[effective.connections()];
            for (int i = 0; i < ops.length; i++) ops[i] = new Ops(effective, i);
            OpenLoopRunner.Result r;
            try {
                OpenLoopRunner.Params p = new OpenLoopRunner.Params(effective.connections(), effective.rate(),
                        effective.warmup(), effective.duration(), Duration.ofSeconds(10));
                r = new OpenLoopRunner(p, ops).run(effective.out());
            } finally {
                for (Ops o : ops) o.close();
            }
            Report.writeSummary(effective.out(), effective, r, env, serverDesc);
            System.out.print(Report.text(effective, r));
            if (r.errorRate() > effective.maxErrorRate()) {
                System.err.printf(Locale.ROOT, "FAILED: error rate %.2f%% exceeds --max-error-rate %.2f%% (first error: %s)%n",
                        100 * r.errorRate(), 100 * effective.maxErrorRate(), r.firstError());
                return false;
            }
            return r.successes() > 0;
        } finally {
            if (server != null) server.shutdown(Duration.ofSeconds(5));
            if (broker != null) broker.close();
        }
    }

    private static void setup(Config c) throws IOException {
        boolean needData = c.prefill() > 0;
        if (!c.createTopic() && !needData) return;
        try (StreamCoreClient client = StreamCoreClient.connect(c.host(), c.port(), Duration.ofSeconds(10))) {
            if (c.createTopic()) {
                try {
                    client.createTopic(c.topic(), c.partitions());
                } catch (StreamCoreException e) {
                    if (e.code() != ErrorCode.TOPIC_EXISTS) throw e;
                }
            }
            byte[] value = new byte[c.recordBytes()];
            for (int part = 0; part < c.partitions(); part++) {
                for (int sent = 0; sent < c.prefill(); sent += 100) {
                    List<ProduceRecord> recs = new ArrayList<>();
                    for (int i = sent; i < Math.min(c.prefill(), sent + 100); i++) {
                        recs.add(new ProduceRecord(System.currentTimeMillis(), new byte[8], value));
                    }
                    client.produceBatch(c.topic(), part, recs);
                }
            }
        }
    }
}
