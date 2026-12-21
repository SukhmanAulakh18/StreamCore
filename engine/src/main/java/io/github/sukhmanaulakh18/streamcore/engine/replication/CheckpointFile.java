package io.github.sukhmanaulakh18.streamcore.engine.replication;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32C;

/**
 * Atomic, checksummed small-file container used by the checkpoint files. Layout (big endian):
 * {@code int32 magic, int32 version, int32 payloadLength, payload, int32 crc32c} where the CRC
 * covers every byte before it. Written to a temp file, fsynced, renamed over the target, then the
 * directory is fsynced.
 */
final class CheckpointFile {
    static final int VERSION = 1;
    private static final int HEADER = 12;

    private CheckpointFile() {}

    static void write(Path file, int magic, byte[] payload) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(HEADER + payload.length + 4);
        buf.putInt(magic).putInt(VERSION).putInt(payload.length).put(payload);
        CRC32C crc = new CRC32C();
        crc.update(buf.array(), 0, buf.position());
        buf.putInt((int) crc.getValue());
        buf.flip();
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            while (buf.hasRemaining()) ch.write(buf);
            ch.force(true);
        }
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
        fsyncDirectory(dir);
    }

    /** Returns the payload, or {@code null} if the file does not exist. */
    static ByteBuffer read(Path file, int magic) throws IOException {
        if (!Files.exists(file)) return null;
        byte[] all = Files.readAllBytes(file);
        if (all.length < HEADER + 4) throw new CorruptCheckpointException(file + ": file too short (" + all.length + " bytes)");
        ByteBuffer buf = ByteBuffer.wrap(all);
        if (buf.getInt() != magic) throw new CorruptCheckpointException(file + ": bad magic");
        int version = buf.getInt();
        if (version != VERSION) throw new CorruptCheckpointException(file + ": unsupported version " + version);
        int len = buf.getInt();
        if (len < 0 || len != all.length - HEADER - 4) throw new CorruptCheckpointException(file + ": bad payload length " + len);
        CRC32C crc = new CRC32C();
        crc.update(all, 0, all.length - 4);
        if ((int) crc.getValue() != buf.getInt(all.length - 4)) throw new CorruptCheckpointException(file + ": CRC32C mismatch");
        return ByteBuffer.wrap(all, HEADER, len).slice();
    }

    private static void fsyncDirectory(Path dir) {
        if (System.getProperty("os.name", "").toLowerCase().startsWith("windows")) return;
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException e) {
            throw new UncheckedIOException("could not fsync directory " + dir, e);
        }
    }
}
