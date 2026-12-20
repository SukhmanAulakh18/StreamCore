package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * ADR-0014 and ADR-0019 as a source scan: the only code that can write records to a user's Kafka cluster is in the
 * replay package, and nothing in main sources calls an Admin method that changes a cluster. Like the SQL rule this is a
 * scan, not a proof: it cannot see reflection or code loaded from elsewhere.
 */
class WriteBoundaryTest {

    private static final Pattern PRODUCER = Pattern.compile("\\bKafkaProducer\\b|\\bProducerRecord\\b|\\bProducer<");
    private static final Pattern ADMIN_WRITES = Pattern.compile(
            "\\.(createTopics|deleteTopics|createPartitions|deleteRecords|alterConfigs|incrementalAlterConfigs|"
                    + "alterConsumerGroupOffsets|deleteConsumerGroups|deleteConsumerGroupOffsets|createAcls|deleteAcls|"
                    + "alterReplicaLogDirs|electLeaders|alterPartitionReassignments|removeMembersFromConsumerGroup)\\(");

    @Test
    void onlyTheReplayPackageUsesAProducerAndNoMainCodeChangesAClusterThroughAdmin() throws IOException {
        Path root = Path.of(System.getProperty("user.dir"), "src/main/java");
        List<String> producerOutsideReplay = new ArrayList<>();
        List<String> adminWrites = new ArrayList<>();
        int producerFiles = 0;
        int scanned = 0;
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String src = Files.readString(file);
                scanned++;
                boolean inReplay = root.relativize(file).toString().contains("/controlplane/replay/");
                if (PRODUCER.matcher(src).find()) {
                    if (inReplay) {
                        producerFiles++;
                    } else {
                        producerOutsideReplay.add(file.getFileName().toString());
                    }
                }
                if (ADMIN_WRITES.matcher(src).find()) {
                    adminWrites.add(file.getFileName().toString());
                }
            }
        }
        assertThat(scanned).isGreaterThan(50);
        assertThat(producerFiles).as("the replay package does use the producer").isGreaterThanOrEqualTo(1);
        assertThat(producerOutsideReplay).isEmpty();
        assertThat(adminWrites).isEmpty();
    }

    @Test
    void theScannerFindsAProducerInAnUnexpectedPlace() {
        assertThat(PRODUCER.matcher("new org.apache.kafka.clients.producer.KafkaProducer<>(p)").find()).isTrue();
        assertThat(ADMIN_WRITES.matcher("admin.deleteRecords(x)").find()).isTrue();
        assertThat(ADMIN_WRITES.matcher("admin.describeTopics(x)").find()).isFalse();
    }
}
