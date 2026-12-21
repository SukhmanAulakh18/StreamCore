package io.github.sukhmanaulakh18.streamcore.loadgen;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.HdrHistogram.Histogram;

/** summary.json and the stdout summary. JSON is written by hand to keep the module free of a JSON dependency. */
final class Report {
    private static final double[] PCTS = {50, 90, 99, 99.9, 99.99};
    private static final String[] NAMES = {"p50", "p90", "p99", "p99.9", "p99.99"};

    private Report() {}

    static void writeSummary(Path out, Config c, OpenLoopRunner.Result r, String envJson, String server) throws IOException {
        StringBuilder b = new StringBuilder(2048);
        b.append("{\n  \"config\": {\n");
        kv(b, "host", c.host(), true);
        kv(b, "port", c.port(), true);
        kv(b, "topic", c.topic(), true);
        kv(b, "partitions", c.partitions(), true);
        kv(b, "workload", c.workload().name().toLowerCase(Locale.ROOT), true);
        kv(b, "targetRatePerSecond", c.rate(), true);
        kv(b, "connections", c.connections(), true);
        kv(b, "recordBytes", c.recordBytes(), true);
        kv(b, "batch", c.batch(), true);
        kv(b, "durationSeconds", c.duration().toMillis() / 1000.0, true);
        kv(b, "warmupSeconds", c.warmup().toMillis() / 1000.0, true);
        kv(b, "createTopic", c.createTopic(), true);
        kv(b, "prefillRecordsPerPartition", c.prefill(), true);
        kv(b, "readTimeoutSeconds", c.readTimeout().toMillis() / 1000.0, true);
        kv(b, "maxErrorRate", c.maxErrorRate(), true);
        kv(b, "server", server, true);
        kv(b, "flushPolicy", c.embeddedDataDir() != null ? c.flushPolicy().name() : "not known to the client (set on the server)", false);
        b.append("  },\n  \"environment\": ").append(envJson.strip().replace("\n", "\n  ")).append(",\n");
        b.append("  \"latencyUnit\": \"microseconds\",\n");
        hist(b, "latencyCorrected", r.corrected());
        hist(b, "latencyUncorrected", r.uncorrected());
        b.append("  \"counts\": {\n");
        kv(b, "successes", r.successes(), true);
        kv(b, "errors", r.errors(), true);
        kv(b, "rejections", r.rejections(), true);
        kv(b, "emptyReads", r.emptyReads(), true);
        kv(b, "errorRate", r.errorRate(), true);
        kv(b, "dropped", r.dropped(), true);
        kv(b, "completedInWindow", r.completedInWindow(), false);
        b.append("  },\n");
        b.append("  \"firstError\": ").append(r.firstError() == null ? "null" : q(r.firstError())).append(",\n");
        b.append("  \"targetRatePerSecond\": ").append(fmt(r.targetRate())).append(",\n");
        b.append("  \"achievedRatePerSecond\": ").append(fmt(r.achievedRate())).append(",\n");
        b.append("  \"saturated\": ").append(r.saturated()).append("\n}\n");
        Files.writeString(out.resolve("summary.json"), b.toString(), StandardCharsets.UTF_8);
    }

    private static void hist(StringBuilder b, String name, Histogram h) {
        b.append("  \"").append(name).append("\": {\n");
        kv(b, "count", h.getTotalCount(), true);
        for (int i = 0; i < PCTS.length; i++) kv(b, NAMES[i], h.getTotalCount() == 0 ? 0 : h.getValueAtPercentile(PCTS[i]), true);
        kv(b, "max", h.getMaxValue(), false);
        b.append("  },\n");
    }

    static String text(Config c, OpenLoopRunner.Result r) {
        StringBuilder b = new StringBuilder();
        b.append(String.format(Locale.ROOT, "workload=%s target=%.1f req/s achieved=%.1f req/s%s%n", c.workload().name().toLowerCase(Locale.ROOT),
                r.targetRate(), r.achievedRate(), r.saturated() ? "  ** SATURATED (achieved < 95% of target, or errors/rejections) **" : ""));
        b.append(String.format(Locale.ROOT, "successes=%d errors=%d (%.2f%%) rejections=%d empty-reads=%d dropped=%d%n", r.successes(), r.errors(), 100 * r.errorRate(), r.rejections(), r.emptyReads(), r.dropped()));
        if (r.firstError() != null) b.append("first error: ").append(r.firstError()).append('\n');
        b.append(String.format(Locale.ROOT, "%-12s %9s %9s %9s %9s %9s %10s  (microseconds)%n", "", "p50", "p90", "p99", "p99.9", "p99.99", "max"));
        row(b, "corrected", r.corrected());
        row(b, "uncorrected", r.uncorrected());
        return b.toString();
    }

    private static void row(StringBuilder b, String name, Histogram h) {
        b.append(String.format(Locale.ROOT, "%-12s", name));
        for (double p : PCTS) b.append(String.format(Locale.ROOT, " %9d", h.getTotalCount() == 0 ? 0 : h.getValueAtPercentile(p)));
        b.append(String.format(Locale.ROOT, " %10d%n", h.getMaxValue()));
    }

    private static void kv(StringBuilder b, String k, Object v, boolean comma) {
        b.append("    \"").append(k).append("\": ");
        if (v instanceof String s) b.append(q(s));
        else if (v instanceof Double d) b.append(fmt(d));
        else b.append(v);
        b.append(comma ? ",\n" : "\n");
    }

    private static String fmt(double d) {
        return String.format(Locale.ROOT, "%.3f", d);
    }

    static String q(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            switch (ch) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch));
                    else b.append(ch);
                }
            }
        }
        return b.append('"').toString();
    }

    /** Output of scripts/bench-env.sh (searched upward from the working directory), or a JSON note when unavailable. */
    static String environmentJson(Path dir) {
        Path script = null;
        for (Path p = Path.of("").toAbsolutePath(); p != null; p = p.getParent()) {
            Path cand = p.resolve("scripts/bench-env.sh");
            if (Files.isRegularFile(cand)) {
                script = cand;
                break;
            }
        }
        if (script == null) return "{\"available\": false, \"reason\": \"scripts/bench-env.sh not found\"}";
        try {
            Files.createDirectories(dir);
            Process p = new ProcessBuilder("bash", script.toString(), dir.toString()).redirectErrorStream(false).start();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0) {
                p.destroyForcibly();
                return "{\"available\": false, \"reason\": \"scripts/bench-env.sh failed\"}";
            }
            String s = new String(out, StandardCharsets.UTF_8).strip();
            return s.startsWith("{") ? s : "{\"available\": false, \"reason\": \"unexpected bench-env.sh output\"}";
        } catch (IOException e) {
            return "{\"available\": false, \"reason\": " + q("bench-env.sh could not run: " + e.getMessage()) + "}";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "{\"available\": false, \"reason\": \"interrupted\"}";
        }
    }
}
