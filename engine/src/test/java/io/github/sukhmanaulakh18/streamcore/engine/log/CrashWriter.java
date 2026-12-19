package io.github.sukhmanaulakh18.streamcore.engine.log;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Child-process program for {@link CrashRecoveryTest}. Appends forever and prints each acknowledged offset to stdout
 * only after {@code append} has returned. The parent kills it with SIGKILL.
 *
 * <p>Args: {@code <dir> <EVERY_APPEND|OS_PAGE_CACHE> <single|batch>}.
 */
public final class CrashWriter {
    private CrashWriter() {}

    /** Small segments so a crash often lands near a segment roll. Shared with the test that reopens the log. */
    static LogConfig config(FlushPolicy policy) {
        return LogConfig.defaults()
                .withMaxRecordBytes(4096)
                .withSegmentBytes(64 * 1024)
                .withIndexIntervalBytes(512)
                .withFlushPolicy(policy);
    }

    static byte[] value(long offset) {
        return ("v" + offset).getBytes(StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        FlushPolicy policy = FlushPolicy.valueOf(args[1]);
        boolean batch = args[2].equals("batch");
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true);
        try (Log log = Log.open(dir, config(policy))) {
            while (true) {
                long end = log.endOffset();
                if (batch) {
                    List<Log.Entry> entries = new ArrayList<>();
                    for (int i = 0; i < 10; i++) {
                        entries.add(new Log.Entry(System.currentTimeMillis(), null, value(end + i)));
                    }
                    long first = log.append(entries);
                    if (first != end) System.exit(3);
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < 10; i++) sb.append(first + i).append('\n');
                    out.print(sb);
                    out.flush();
                } else {
                    long off = log.append(null, value(end));
                    if (off != end) System.exit(3);
                    out.println(off);
                    out.flush();
                }
            }
        }
    }
}
