package io.github.sukhmanaulakh18.streamcore.loadgen;

import io.github.sukhmanaulakh18.streamcore.engine.log.FlushPolicy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

/** Parsed command line of {@link LoadGen}. */
public record Config(
        String host,
        int port,
        String topic,
        int partitions,
        Workload workload,
        double rate,
        int connections,
        int recordBytes,
        int batch,
        Duration duration,
        Duration warmup,
        Path out,
        boolean createTopic,
        Path embeddedDataDir,
        FlushPolicy flushPolicy,
        int prefill,
        Duration readTimeout,
        double maxErrorRate) {

    public enum Workload { PRODUCE, FETCH, MIXED }

    public static final String USAGE = String.join(
            "\n",
            "usage: LoadGen --out <dir> [--host 127.0.0.1] [--port 7171] [--topic loadgen] [--partitions 1]",
            "               [--workload produce|fetch|mixed] --rate <req/s total> [--connections 4] [--record-bytes 1024]",
            "               [--batch 1] [--duration 60s] [--warmup 10s] [--create-topic] [--prefill <records/partition>]",
            "               [--embedded-server <data dir>] [--flush-policy OS_PAGE_CACHE|EVERY_APPEND]",
            "               [--read-timeout 10s] [--max-error-rate 0.01]   (exit 1 when errors/requests exceeds the rate)");

    public Config {
        if (rate <= 0) throw new IllegalArgumentException("--rate must be > 0");
        if (connections < 1) throw new IllegalArgumentException("--connections must be >= 1");
        if (partitions < 1) throw new IllegalArgumentException("--partitions must be >= 1");
        if (recordBytes < 0) throw new IllegalArgumentException("--record-bytes must be >= 0");
        if (batch < 1) throw new IllegalArgumentException("--batch must be >= 1");
        if (duration.isZero() || duration.isNegative()) throw new IllegalArgumentException("--duration must be positive");
        if (warmup.isNegative()) throw new IllegalArgumentException("--warmup must be >= 0");
        if (out == null) throw new IllegalArgumentException("--out is required");
        if (prefill < 0) throw new IllegalArgumentException("--prefill must be >= 0");
        if (readTimeout.isZero() || readTimeout.isNegative()) throw new IllegalArgumentException("--read-timeout must be positive");
        if (maxErrorRate < 0 || maxErrorRate > 1) throw new IllegalArgumentException("--max-error-rate must be between 0 and 1");
    }

    public static Config parse(String[] args) {
        String host = "127.0.0.1";
        int port = 7171;
        String topic = "loadgen";
        int partitions = 1;
        Workload workload = Workload.PRODUCE;
        double rate = -1;
        int connections = 4;
        int recordBytes = 1024;
        int batch = 1;
        Duration duration = Duration.ofSeconds(60);
        Duration warmup = Duration.ofSeconds(10);
        Path out = null;
        boolean createTopic = false;
        Path embedded = null;
        FlushPolicy policy = FlushPolicy.OS_PAGE_CACHE;
        int prefill = -1;
        Duration readTimeout = Duration.ofSeconds(10);
        double maxErrorRate = 0.01;
        try {
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "--host" -> host = args[++i];
                    case "--port" -> port = Integer.parseInt(args[++i]);
                    case "--topic" -> topic = args[++i];
                    case "--partitions" -> partitions = Integer.parseInt(args[++i]);
                    case "--workload" -> workload = Workload.valueOf(args[++i].toUpperCase(Locale.ROOT));
                    case "--rate" -> rate = Double.parseDouble(args[++i]);
                    case "--connections" -> connections = Integer.parseInt(args[++i]);
                    case "--record-bytes" -> recordBytes = Integer.parseInt(args[++i]);
                    case "--batch" -> batch = Integer.parseInt(args[++i]);
                    case "--duration" -> duration = parseDuration(args[++i]);
                    case "--warmup" -> warmup = parseDuration(args[++i]);
                    case "--out" -> out = Path.of(args[++i]);
                    case "--create-topic" -> createTopic = true;
                    case "--embedded-server" -> embedded = Path.of(args[++i]);
                    case "--flush-policy" -> policy = FlushPolicy.valueOf(args[++i].toUpperCase(Locale.ROOT));
                    case "--prefill" -> prefill = Integer.parseInt(args[++i]);
                    case "--read-timeout" -> readTimeout = parseDuration(args[++i]);
                    case "--max-error-rate" -> maxErrorRate = Double.parseDouble(args[++i]);
                    default -> throw new IllegalArgumentException("unknown argument " + a);
                }
            }
        } catch (ArrayIndexOutOfBoundsException e) {
            throw new IllegalArgumentException("missing value for the last argument");
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid number: " + e.getMessage());
        }
        if (prefill < 0) prefill = workload == Workload.FETCH && createTopic ? 10_000 : 0;
        return new Config(host, port, topic, partitions, workload, rate, connections, recordBytes, batch, duration,
                warmup, out, createTopic, embedded, policy, prefill, readTimeout, maxErrorRate);
    }

    /** Accepts {@code 500ms}, {@code 60s}, {@code 2m}, or a bare number of seconds. */
    public static Duration parseDuration(String s) {
        String t = s.trim().toLowerCase(Locale.ROOT);
        try {
            if (t.endsWith("ms")) return Duration.ofMillis(Long.parseLong(t.substring(0, t.length() - 2)));
            if (t.endsWith("s")) return Duration.ofMillis(Math.round(Double.parseDouble(t.substring(0, t.length() - 1)) * 1000));
            if (t.endsWith("m")) return Duration.ofSeconds(Long.parseLong(t.substring(0, t.length() - 1)) * 60);
            return Duration.ofMillis(Math.round(Double.parseDouble(t) * 1000));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid duration '" + s + "' (use e.g. 500ms, 60s, 2m)");
        }
    }
}
