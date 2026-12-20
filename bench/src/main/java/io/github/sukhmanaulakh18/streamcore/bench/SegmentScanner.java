package io.github.sukhmanaulakh18.streamcore.bench;

import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import io.github.sukhmanaulakh18.streamcore.engine.log.RecordFormat;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

/**
 * Benchmark-only read-path variants. They scan sealed {@code .log} segment files from the first record to the last
 * and deliver the same {@link Record} values as {@link Log#read}.
 *
 * <p><b>Format dependency:</b> these classes parse the on-disk record layout directly (version 1, big-endian,
 * see {@code docs/engine/storage-format.md} and {@link RecordFormat}). They exist only to measure alternatives
 * to the engine's read path; if the format changes they must change with it, and
 * {@code SegmentScannerTest} fails until they do. They ignore the {@code .index} file and expect complete,
 * flushed segments (no torn tail).
 *
 * <p>Both variants reuse one {@link CRC32C} instance and read-window; they still allocate the {@link Record} and its
 * key and value arrays, as the engine does, so the difference measured is I/O strategy, buffer reuse and CRC instance reuse.
 */
public abstract class SegmentScanner implements Closeable {

    /** Scans every record in offset order. */
    public abstract void scan(Consumer<Record> sink) throws IOException;

    static List<Path> logFiles(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".log")).sorted().toList();
        }
    }

    /**
     * Decodes the whole record at {@code start} (length prefix included) and returns it. The record must end at or
     * before {@code buf.limit()}. Leaves position and limit of {@code buf} as they were.
     */
    static Record decode(ByteBuffer buf, int start, int total, CRC32C crc) {
        int savedLimit = buf.limit();
        int end = start + total;
        int body = buf.getInt(start);
        if (body < RecordFormat.FIXED_BODY || start + RecordFormat.LENGTH_FIELD + body != end) {
            throw new IllegalStateException("bad record length " + body);
        }
        crc.reset();
        buf.limit(end).position(start + 8);
        crc.update(buf);
        buf.limit(savedLimit);
        if (buf.getInt(start + 4) != (int) crc.getValue()) throw new IllegalStateException("CRC32C mismatch");
        int p = start + 8;
        if (buf.get(p) != RecordFormat.MAGIC_V1 || buf.get(p + 1) != 0) throw new IllegalStateException("bad magic/attrs");
        long offset = buf.getLong(p + 2);
        long timestamp = buf.getLong(p + 10);
        int keyLen = buf.getInt(p + 18);
        int valueLen = buf.getInt(p + 22);
        p += 26;
        byte[] key = null;
        if (keyLen >= 0) {
            key = new byte[keyLen];
            buf.get(p, key);
            p += keyLen;
        }
        byte[] value = new byte[valueLen];
        buf.get(p, value);
        return new Record(offset, timestamp, key, value);
    }

    /** Reads each segment with positional {@code FileChannel} reads into one reused heap buffer. */
    public static final class ChannelReused extends SegmentScanner {
        private final List<FileChannel> channels = new ArrayList<>();
        private final CRC32C crc = new CRC32C();
        private ByteBuffer window;

        public ChannelReused(Path dir, int windowBytes) throws IOException {
            for (Path p : logFiles(dir)) channels.add(FileChannel.open(p, StandardOpenOption.READ));
            this.window = ByteBuffer.allocate(windowBytes);
        }

        @Override
        public void scan(Consumer<Record> sink) throws IOException {
            for (FileChannel ch : channels) {
                long filePos = 0;
                long size = ch.size();
                int pos = 0; // parse position inside the window
                int limit = 0; // end of valid data inside the window
                while (true) {
                    int avail = limit - pos;
                    int need = 0;
                    if (avail >= RecordFormat.LENGTH_FIELD) {
                        need = RecordFormat.LENGTH_FIELD + window.getInt(pos);
                        if (avail >= need) {
                            window.limit(limit);
                            sink.accept(decode(window, pos, need, crc));
                            pos += need;
                            continue;
                        }
                    }
                    if (filePos >= size) {
                        if (avail == 0) break;
                        throw new IllegalStateException("truncated record at end of segment");
                    }
                    // Not a whole record in the window: move the tail to the front and refill.
                    if (need > window.capacity()) {
                        ByteBuffer bigger = ByteBuffer.allocate(need);
                        System.arraycopy(window.array(), pos, bigger.array(), 0, avail);
                        window = bigger;
                    } else if (avail > 0 && pos > 0) {
                        System.arraycopy(window.array(), pos, window.array(), 0, avail);
                    }
                    window.clear().position(avail);
                    int n = ch.read(window, filePos);
                    if (n <= 0) throw new IllegalStateException("unexpected end of file");
                    filePos += n;
                    pos = 0;
                    limit = avail + n;
                }
            }
        }

        @Override
        public void close() throws IOException {
            for (FileChannel ch : channels) ch.close();
        }
    }

    /** Maps each segment read-only and parses straight from the mapping. Mappings are released by GC, not by {@link #close()}. */
    public static final class Mapped extends SegmentScanner {
        private final List<ByteBuffer> maps = new ArrayList<>();
        private final CRC32C crc = new CRC32C();

        public Mapped(Path dir) throws IOException {
            for (Path p : logFiles(dir)) {
                try (FileChannel ch = FileChannel.open(p, StandardOpenOption.READ)) {
                    maps.add(ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size()));
                }
            }
        }

        @Override
        public void scan(Consumer<Record> sink) {
            for (ByteBuffer map : maps) {
                int pos = 0;
                int size = map.capacity();
                while (pos < size) {
                    if (size - pos < RecordFormat.LENGTH_FIELD) throw new IllegalStateException("truncated record at end of segment");
                    int total = RecordFormat.LENGTH_FIELD + map.getInt(pos);
                    if (total > size - pos) throw new IllegalStateException("truncated record at end of segment");
                    sink.accept(decode(map, pos, total, crc));
                    pos += total;
                }
            }
        }

        @Override
        public void close() {
            maps.clear();
        }
    }

    /** The engine's own read path, scanned in {@code maxBytes} chunks: the baseline the variants are compared with. */
    public static final class Engine extends SegmentScanner {
        private final Log log;
        private final int maxBytes;

        public Engine(Log log, int maxBytes) {
            this.log = log;
            this.maxBytes = maxBytes;
        }

        @Override
        public void scan(Consumer<Record> sink) throws IOException {
            long offset = log.startOffset();
            while (true) {
                List<Record> batch = log.read(offset, maxBytes);
                if (batch.isEmpty()) return;
                for (Record r : batch) sink.accept(r);
                offset = batch.getLast().offset() + 1;
            }
        }

        @Override
        public void close() {}
    }
}
