package io.github.sukhmanaulakh18.streamcore.engine.demo;

import io.github.sukhmanaulakh18.streamcore.engine.log.FlushPolicy;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Writes events to a log, closes it, reopens it (running recovery), reads everything back and
 * verifies every checksum. A smoke test you can run, not a benchmark: timings here are not measurements.
 *
 * <p>Usage: {@code ./gradlew :engine:run --args="[dir] [count] [every-append|page-cache]"}
 */
public final class LogDemo {

    private LogDemo() {}

    public static void main(String[] args) throws Exception {
        Path dir = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("streamcore-demo");
        int count = args.length > 1 ? Integer.parseInt(args[1]) : 10_000;
        FlushPolicy policy = args.length > 2 && args[2].equals("page-cache") ? FlushPolicy.OS_PAGE_CACHE : FlushPolicy.EVERY_APPEND;
        LogConfig config = LogConfig.defaults().withMaxRecordBytes(64 << 10).withSegmentBytes(1 << 20).withFlushPolicy(policy);

        long firstNew;
        try (Log log = Log.open(dir, config)) {
            firstNew = log.endOffset();
            List<Log.Entry> batch = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String key = "user-" + (i % 100);
                String value = "{\"event\":\"page_view\",\"seq\":" + i + "}";
                batch.add(Log.Entry.of(key.getBytes(StandardCharsets.UTF_8), value.getBytes(StandardCharsets.UTF_8)));
                if (batch.size() == 100) {
                    log.append(batch);
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) log.append(batch);
        }

        try (Log log = Log.open(dir, config)) {
            log.verify();
            long read = 0;
            long offset = firstNew;
            Record last = null;
            while (offset < log.endOffset()) {
                List<Record> records = log.read(offset, 1 << 20);
                read += records.size();
                last = records.getLast();
                offset = last.offset() + 1;
            }
            System.out.printf("dir:          %s%n", dir.toAbsolutePath());
            System.out.printf("flush policy: %s%n", policy);
            System.out.printf("appended:     %d records (offsets %d..%d)%n", count, firstNew, log.endOffset() - 1);
            System.out.printf("read back:    %d records after reopen, all checksums valid%n", read);
            System.out.printf("segments:     %d, %d bytes on disk%n", log.segmentCount(), log.sizeBytes());
            if (last != null) {
                System.out.printf("last record:  offset %d, value %s%n", last.offset(), new String(last.value(), StandardCharsets.UTF_8));
            }
            if (read != count) throw new IllegalStateException("expected " + count + " records but read " + read);
        }
    }
}
