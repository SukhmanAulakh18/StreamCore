package io.github.sukhmanaulakh18.streamcore.engine.log;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.engine.testing.Seeds;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Random sequences of appends, batch appends, reopens and reads must match a plain in-memory list.
 * A failure names the seed and the try, which replay the same sequence (see {@link Seeds}).
 */
class LogPropertyTest {

    private record Op(String kind, byte[] value) {
    }

    private static final List<String> KINDS = List.of("append", "append", "append", "batch", "read", "reopen");

    @Test
    void logBehavesLikeAList() throws Exception {
        Seeds.check(301, 60, r -> matchesList(operations(r)));
        matchesList(List.of());
        for (String kind : KINDS) {
            matchesList(List.of(new Op(kind, new byte[0])));
            matchesList(List.of(new Op(kind, new byte[200])));
        }
        matchesList(Collections.nCopies(80, new Op("batch", new byte[200])));
    }

    private static List<Op> operations(Random r) {
        List<Op> ops = new ArrayList<>();
        for (int i = Seeds.intIn(r, 0, 80); i > 0; i--) {
            ops.add(new Op(KINDS.get(r.nextInt(KINDS.size())), Seeds.bytes(r, 200)));
        }
        return ops;
    }

    private static void matchesList(List<Op> ops) throws Exception {
        Path dir = Files.createTempDirectory("streamcore-prop");
        List<byte[]> model = new ArrayList<>();
        LogConfig config = TestLogs.small();
        Log log = Log.open(dir, config);
        try {
            for (Op op : ops) {
                switch (op.kind()) {
                    case "append" -> assertThat(log.append(null, op.value())).isEqualTo(model.size());
                    case "batch" -> {
                        assertThat(log.append(List.of(Log.Entry.of(null, op.value()), Log.Entry.of(null, op.value()))))
                                .isEqualTo(model.size());
                        model.add(op.value());
                    }
                    case "reopen" -> {
                        log.close();
                        log = Log.open(dir, config);
                    }
                    default -> {
                        if (!model.isEmpty()) {
                            int offset = Math.floorMod(Arrays.hashCode(op.value()), model.size());
                            assertThat(log.read(offset, 1).getFirst().value()).isEqualTo(model.get(offset));
                        }
                    }
                }
                if (op.kind().equals("append") || op.kind().equals("batch")) model.add(op.value());
                assertThat(log.endOffset()).isEqualTo(model.size());
            }
            List<Record> all = LogTest.readAll(log, 0);
            assertThat(all).hasSize(model.size());
            for (int i = 0; i < model.size(); i++) assertThat(all.get(i).value()).isEqualTo(model.get(i));
        } finally {
            log.close();
        }
    }
}
