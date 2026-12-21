package io.github.sukhmanaulakh18.streamcore.engine.log;

import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.bytes;
import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.files;
import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.small;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What happens after a crash or disk damage. Each test simulates one failure on disk, then reopens. */
class RecoveryTest {

    @TempDir
    Path dir;

    private void writeRecords(int count) throws Exception {
        try (Log log = Log.open(dir, small())) {
            for (int i = 0; i < count; i++) log.append(null, bytes("value-" + i));
        }
    }

    private Path newestLog() throws Exception {
        return files(dir, ".log").getLast();
    }

    private static void flipByte(Path file, long position) throws Exception {
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "rw")) {
            f.seek(position);
            int b = f.read();
            f.seek(position);
            f.write(b ^ 0xFF);
        }
    }

    @Test
    void truncatesATornTrailingRecord() throws Exception {
        writeRecords(10);
        Path log = newestLog();
        long size = Files.size(log);
        try (RandomAccessFile f = new RandomAccessFile(log.toFile(), "rw")) {
            f.setLength(size - 3); // the last record lost its final bytes mid-write
        }
        try (Log reopened = Log.open(dir, small())) {
            assertThat(reopened.endOffset()).isEqualTo(9);
            assertThat(reopened.append(null, bytes("next"))).isEqualTo(9);
            reopened.verify();
        }
    }

    @Test
    void truncatesAPartialLengthPrefix() throws Exception {
        writeRecords(5);
        try (RandomAccessFile f = new RandomAccessFile(newestLog().toFile(), "rw")) {
            f.seek(f.length());
            f.write(new byte[] {0, 0}); // only half of the next length field made it to disk
        }
        try (Log reopened = Log.open(dir, small())) {
            assertThat(reopened.endOffset()).isEqualTo(5);
            reopened.verify();
        }
    }

    @Test
    void truncatesTrailingGarbage() throws Exception {
        writeRecords(5);
        try (RandomAccessFile f = new RandomAccessFile(newestLog().toFile(), "rw")) {
            f.seek(f.length());
            f.write(new byte[] {0, 0, 0, 40, 1, 2, 3, 4, 5, 6, 7, 8, 9});
        }
        try (Log reopened = Log.open(dir, small())) {
            assertThat(reopened.endOffset()).isEqualTo(5);
        }
    }

    @Test
    void corruptLastRecordInTheActiveSegmentCutsTheLogThere() throws Exception {
        writeRecords(3); // all in one segment
        Path log = newestLog();
        int recordSize = RecordFormat.sizeOf(null, bytes("value-0"));
        flipByte(log, 2L * recordSize + 20L); // inside the last record: nothing valid follows, so it is a torn tail
        try (Log reopened = Log.open(dir, small())) {
            assertThat(reopened.endOffset()).isEqualTo(2);
            assertThat(Files.size(log)).isEqualTo(2L * recordSize);
        }
    }

    @Test
    void corruptionInASealedSegmentIsReportedNotRepaired() throws Exception {
        writeRecords(200);
        Path sealed = files(dir, ".log").getFirst();
        long sizeBefore = Files.size(sealed);
        flipByte(sealed, 30);
        try (Log reopened = Log.open(dir, small())) {
            // Opening only spot-checks sealed segments; a read or verify finds the damage.
            assertThatThrownBy(() -> reopened.read(0, 100)).isInstanceOf(CorruptRecordException.class);
            assertThatThrownBy(reopened::verify).isInstanceOf(CorruptLogException.class);
        }
        assertThat(Files.size(sealed)).isEqualTo(sizeBefore);
    }

    @Test
    void damagedTailOfASealedSegmentFailsToOpen() throws Exception {
        writeRecords(200);
        Path sealed = files(dir, ".log").getFirst();
        flipByte(sealed, Files.size(sealed) - 2);
        assertThatThrownBy(() -> Log.open(dir, small())).isInstanceOf(CorruptLogException.class);
    }

    @Test
    void missingSegmentIsAGapAndFailsToOpen() throws Exception {
        writeRecords(200);
        List<Path> logs = files(dir, ".log");
        assertThat(logs.size()).isGreaterThanOrEqualTo(3);
        Files.delete(logs.get(1));
        assertThatThrownBy(() -> Log.open(dir, small()))
                .isInstanceOf(CorruptLogException.class)
                .hasMessageContaining("gap");
    }

    @Test
    void rebuildsMissingOrDamagedIndexFiles() throws Exception {
        writeRecords(200);
        List<Path> indexes = files(dir, ".index");
        Files.delete(indexes.getFirst());
        Files.write(indexes.get(1), new byte[] {1, 2, 3}); // not a whole entry
        try (Log reopened = Log.open(dir, small())) {
            for (int offset = 0; offset < 200; offset += 7) {
                assertThat(reopened.read(offset, 1).getFirst().offset()).isEqualTo(offset);
            }
        }
        assertThat(Files.size(files(dir, ".index").getFirst())).isPositive();
    }

    @Test
    void staleIndexEntryIsDetectedAndRebuilt() throws Exception {
        writeRecords(200);
        Path index = files(dir, ".index").getFirst();
        flipByte(index, Files.size(index) - 1); // last entry now points at the wrong position
        try (Log reopened = Log.open(dir, small())) {
            for (int offset = 0; offset < 200; offset++) {
                assertThat(reopened.read(offset, 1).getFirst().offset()).isEqualTo(offset);
            }
        }
    }
}
