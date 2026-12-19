package io.github.sukhmanaulakh18.streamcore.engine.log;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

final class TestLogs {
    private TestLogs() {}

    /** Small segments and a dense index so tests cross segment and index boundaries quickly. */
    static LogConfig small() {
        return LogConfig.defaults().withMaxRecordBytes(512).withSegmentBytes(1024).withIndexIntervalBytes(128);
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String str(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    static List<Path> files(Path dir, String suffix) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.toString().endsWith(suffix)).sorted().toList();
        }
    }
}
