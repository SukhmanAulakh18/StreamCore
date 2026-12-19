package io.github.sukhmanaulakh18.streamcore.engine.broker;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

final class Fs {
    private Fs() {}

    /** Makes a new file name durable. Directories cannot be opened this way on Windows. */
    static void fsyncDirectory(Path dir) {
        if (System.getProperty("os.name", "").toLowerCase().startsWith("windows")) return;
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException e) {
            throw new UncheckedIOException("could not fsync directory " + dir, e);
        }
    }
}
