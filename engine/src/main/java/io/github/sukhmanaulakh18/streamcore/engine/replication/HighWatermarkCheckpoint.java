package io.github.sukhmanaulakh18.streamcore.engine.replication;

import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Per-broker-dir file {@code replication-offset-checkpoint} mapping (topic, partition) to its high
 * watermark. Same atomic write and CRC32C rules as {@link LeaderEpochCache}; a corrupt file raises
 * {@link CorruptCheckpointException}.
 */
public final class HighWatermarkCheckpoint {
    public static final String FILE_NAME = "replication-offset-checkpoint";
    static final int MAGIC = 0x53434857; // "SCHW"

    private final Path file;

    public HighWatermarkCheckpoint(Path brokerDir) {
        this.file = brokerDir.resolve(FILE_NAME);
    }

    public void write(Map<TopicPartition, Long> highWatermarks) throws IOException {
        int size = 4;
        Map<TopicPartition, byte[]> names = new HashMap<>();
        for (TopicPartition tp : highWatermarks.keySet()) {
            byte[] n = tp.topic().getBytes(StandardCharsets.UTF_8);
            names.put(tp, n);
            size += 2 + n.length + 4 + 8;
        }
        ByteBuffer b = ByteBuffer.allocate(size);
        b.putInt(highWatermarks.size());
        for (Map.Entry<TopicPartition, Long> e : highWatermarks.entrySet()) {
            byte[] n = names.get(e.getKey());
            if (n.length > Short.MAX_VALUE) throw new IllegalArgumentException("topic name too long");
            if (e.getValue() < 0) throw new IllegalArgumentException("negative high watermark");
            b.putShort((short) n.length).put(n).putInt(e.getKey().partition()).putLong(e.getValue());
        }
        CheckpointFile.write(file, MAGIC, b.array());
    }

    /** Reads the file; empty map if it does not exist. */
    public Map<TopicPartition, Long> read() throws IOException {
        ByteBuffer p = CheckpointFile.read(file, MAGIC);
        Map<TopicPartition, Long> out = new HashMap<>();
        if (p == null) return out;
        try {
            int n = p.getInt();
            if (n < 0) throw new CorruptCheckpointException(file + ": negative count");
            for (int i = 0; i < n; i++) {
                int len = p.getShort();
                if (len < 0 || len > p.remaining()) throw new CorruptCheckpointException(file + ": bad topic length");
                byte[] name = new byte[len];
                p.get(name);
                int partition = p.getInt();
                long hw = p.getLong();
                if (partition < 0 || hw < 0) throw new CorruptCheckpointException(file + ": negative value");
                out.put(new TopicPartition(new String(name, StandardCharsets.UTF_8), partition), hw);
            }
        } catch (java.nio.BufferUnderflowException e) {
            throw new CorruptCheckpointException(file + ": truncated payload");
        }
        if (p.hasRemaining()) throw new CorruptCheckpointException(file + ": trailing bytes");
        return out;
    }
}
