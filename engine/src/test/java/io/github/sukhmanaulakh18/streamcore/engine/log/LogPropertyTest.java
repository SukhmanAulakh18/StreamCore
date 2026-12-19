package io.github.sukhmanaulakh18.streamcore.engine.log;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import net.jqwik.api.Tuple.Tuple2;

/**
 * Random sequences of appends, batch appends, reopens and reads must match a plain in-memory list.
 * jqwik shrinks a failing sequence to the smallest one that still breaks.
 */
class LogPropertyTest {

    @Property(tries = 60)
    void logBehavesLikeAList(@ForAll("operations") List<Tuple2<String, byte[]>> ops) throws Exception {
        Path dir = Files.createTempDirectory("streamcore-prop");
        List<byte[]> model = new ArrayList<>();
        LogConfig config = TestLogs.small();
        Log log = Log.open(dir, config);
        try {
            for (Tuple2<String, byte[]> op : ops) {
                switch (op.get1()) {
                    case "append" -> assertThat(log.append(null, op.get2())).isEqualTo(model.size());
                    case "batch" -> {
                        assertThat(log.append(List.of(Log.Entry.of(null, op.get2()), Log.Entry.of(null, op.get2()))))
                                .isEqualTo(model.size());
                        model.add(op.get2());
                    }
                    case "reopen" -> {
                        log.close();
                        log = Log.open(dir, config);
                    }
                    default -> {
                        if (!model.isEmpty()) {
                            int offset = Math.floorMod(Arrays.hashCode(op.get2()), model.size());
                            assertThat(log.read(offset, 1).getFirst().value()).isEqualTo(model.get(offset));
                        }
                    }
                }
                if (op.get1().equals("append") || op.get1().equals("batch")) model.add(op.get2());
                assertThat(log.endOffset()).isEqualTo(model.size());
            }
            List<Record> all = LogTest.readAll(log, 0);
            assertThat(all).hasSize(model.size());
            for (int i = 0; i < model.size(); i++) assertThat(all.get(i).value()).isEqualTo(model.get(i));
        } finally {
            log.close();
        }
    }

    @Provide
    Arbitrary<List<Tuple2<String, byte[]>>> operations() {
        Arbitrary<String> kind = Arbitraries.of("append", "append", "append", "batch", "read", "reopen");
        Arbitrary<byte[]> value = Arbitraries.bytes().array(byte[].class).ofMaxSize(200);
        return kind.flatMap(k -> value.map(v -> Tuple.of(k, v))).list().ofMaxSize(80);
    }
}
