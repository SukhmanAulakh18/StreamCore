package io.github.sukhmanaulakh18.streamcore.engine.broker;

import io.github.sukhmanaulakh18.streamcore.engine.log.CorruptLogException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

/**
 * Committed consumer-group offsets, one checkpoint file per group: {@code <group>.offsets}.
 *
 * <pre>
 * int32 magic 0x53434F31 ("SCO1") | int32 entryCount
 * entries (sorted by topic, partition): int16 topicLength | topic UTF-8 | int32 partition | int64 offset
 * int32 crc32c over every preceding byte
 * </pre>
 *
 * A file is replaced atomically (temp file, fsync, atomic rename, directory fsync), so a reader sees the old
 * file or the new one, never a mixture. A damaged file is never reset: that would silently reprocess or skip data.
 */
final class OffsetStore {
    private static final int MAGIC = 0x5343_4F31;
    private static final String SUFFIX = ".offsets";
    private static final String TMP_SUFFIX = ".offsets.tmp";

    private static final class GroupState {
        Map<TopicPartition, Long> offsets = Map.of();
    }

    private final Path dir;
    private final Map<String, GroupState> groups = new ConcurrentHashMap<>();

    private OffsetStore(Path dir) {
        this.dir = dir;
    }

    static OffsetStore open(Path offsetsDir) throws IOException {
        Files.createDirectories(offsetsDir);
        OffsetStore store = new OffsetStore(offsetsDir);
        List<Path> files;
        try (Stream<Path> s = Files.list(offsetsDir)) {
            files = s.sorted().toList();
        }
        for (Path f : files) {
            String name = f.getFileName().toString();
            if (name.endsWith(TMP_SUFFIX)) {
                Files.delete(f); // interrupted write; the previously committed file is intact
            }
        }
        for (Path f : files) {
            String name = f.getFileName().toString();
            if (!name.endsWith(SUFFIX)) continue;
            String group = name.substring(0, name.length() - SUFFIX.length());
            GroupState st = new GroupState();
            st.offsets = load(f);
            store.groups.put(group, st);
        }
        return store;
    }

    private static Map<TopicPartition, Long> load(Path f) throws IOException {
        byte[] data = Files.readAllBytes(f);
        String where = "offsets file " + f.getFileName();
        if (data.length < 12) throw new CorruptLogException(where + ": too short (" + data.length + " bytes)");
        CRC32C crc = new CRC32C();
        crc.update(data, 0, data.length - 4);
        ByteBuffer buf = ByteBuffer.wrap(data); // big-endian by default
        int stored = buf.getInt(data.length - 4);
        if ((int) crc.getValue() != stored) throw new CorruptLogException(where + ": checksum mismatch");
        if (buf.getInt() != MAGIC) throw new CorruptLogException(where + ": bad magic");
        int count = buf.getInt();
        int limit = data.length - 4;
        if (count < 0) throw new CorruptLogException(where + ": negative entry count");
        Map<TopicPartition, Long> out = new HashMap<>();
        try {
            for (int i = 0; i < count; i++) {
                int len = buf.getShort() & 0xFFFF;
                if (buf.position() + len + 12 > limit) throw new CorruptLogException(where + ": entry overruns file");
                byte[] t = new byte[len];
                buf.get(t);
                int partition = buf.getInt();
                long offset = buf.getLong();
                if (partition < 0 || offset < 0) throw new CorruptLogException(where + ": invalid entry");
                out.put(new TopicPartition(new String(t, StandardCharsets.UTF_8), partition), offset);
            }
        } catch (java.nio.BufferUnderflowException e) {
            throw new CorruptLogException(where + ": truncated entries", e);
        }
        if (buf.position() != limit) throw new CorruptLogException(where + ": trailing bytes after entries");
        if (out.size() != count) throw new CorruptLogException(where + ": duplicate entries");
        return out;
    }

    void commit(String group, Map<TopicPartition, Long> offsets) throws IOException {
        GroupState st = groups.computeIfAbsent(group, g -> new GroupState());
        synchronized (st) {
            Map<TopicPartition, Long> merged = new HashMap<>(st.offsets);
            merged.putAll(offsets);
            // shortcut: rewrites the whole group file per commit, O(partitions in group); move to an append-only offsets log if a benchmark shows commit cost matters.
            write(group, merged);
            st.offsets = merged; // swap only after the write succeeded
        }
    }

    private void write(String group, Map<TopicPartition, Long> map) throws IOException {
        List<Map.Entry<TopicPartition, Long>> entries = new ArrayList<>(map.entrySet());
        entries.sort(Comparator.comparing((Map.Entry<TopicPartition, Long> e) -> e.getKey().topic())
                .thenComparingInt(e -> e.getKey().partition()));
        int size = 8 + 4;
        List<byte[]> topics = new ArrayList<>();
        for (Map.Entry<TopicPartition, Long> e : entries) {
            byte[] t = e.getKey().topic().getBytes(StandardCharsets.UTF_8);
            if (t.length > Short.MAX_VALUE) throw new IllegalArgumentException("topic name too long");
            topics.add(t);
            size += 2 + t.length + 12;
        }
        ByteBuffer buf = ByteBuffer.allocate(size);
        buf.putInt(MAGIC).putInt(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            byte[] t = topics.get(i);
            buf.putShort((short) t.length).put(t);
            buf.putInt(entries.get(i).getKey().partition()).putLong(entries.get(i).getValue());
        }
        CRC32C crc = new CRC32C();
        crc.update(buf.array(), 0, size - 4);
        buf.putInt((int) crc.getValue());
        buf.flip();

        Path tmp = dir.resolve(group + TMP_SUFFIX);
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            while (buf.hasRemaining()) ch.write(buf);
            ch.force(true);
        }
        Files.move(tmp, dir.resolve(group + SUFFIX), StandardCopyOption.ATOMIC_MOVE);
        Fs.fsyncDirectory(dir);
    }

    OptionalLong committed(String group, TopicPartition tp) {
        GroupState st = groups.get(group);
        if (st == null) return OptionalLong.empty();
        synchronized (st) {
            Long v = st.offsets.get(tp);
            return v == null ? OptionalLong.empty() : OptionalLong.of(v);
        }
    }

    Map<TopicPartition, Long> committed(String group) {
        GroupState st = groups.get(group);
        if (st == null) return Map.of();
        synchronized (st) {
            return Collections.unmodifiableMap(new HashMap<>(st.offsets));
        }
    }

    Set<String> groups() {
        return Collections.unmodifiableSet(new TreeSet<>(groups.keySet()));
    }
}
