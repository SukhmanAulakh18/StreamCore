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
 * replay package, and the only Admin methods in main sources that change a cluster are the topic creation of ADR-0032 and the
 * offset reset of ADR-0038. Like the SQL rule this is a
 * scan, not a proof: it cannot see reflection or code loaded from elsewhere.
 */
class WriteBoundaryTest {

    private static final Pattern PRODUCER = Pattern.compile("\\bKafkaProducer\\b|\\bProducerRecord\\b|\\bProducer<");
    private static final Pattern ADMIN_WRITES = Pattern.compile(
            "\\.(createTopics|deleteTopics|createPartitions|deleteRecords|alterConfigs|incrementalAlterConfigs|"
                    + "alterConsumerGroupOffsets|deleteConsumerGroups|deleteConsumerGroupOffsets|createAcls|deleteAcls|"
                    + "alterReplicaLogDirs|electLeaders|alterPartitionReassignments|removeMembersFromConsumerGroup)\\(");

    @Test
    void onlyTheReplayPackageUsesAProducerAndOnlyTwoThingsWriteThroughAdmin() throws IOException {
        Path root = Path.of(System.getProperty("user.dir"), "src/main/java");
        List<String> producerOutsideReplay = new ArrayList<>();
        List<String> adminWrites = new ArrayList<>();
        List<String> offsetWriters = new ArrayList<>();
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
                // Calls only: the session and its timing wrapper declare and delegate it.
                if (src.contains(".alterCommittedOffsets(") && !file.toString().contains("/controlplane/kafka/")) {
                    offsetWriters.add(file.getFileName().toString());
                }
                if (ADMIN_WRITES.matcher(src).find()) {
                    adminWrites.add(file.getFileName().toString());
                }
            }
        }
        assertThat(scanned).isGreaterThan(50);
        assertThat(producerFiles).as("the replay package does use the producer").isGreaterThanOrEqualTo(1);
        assertThat(producerOutsideReplay).isEmpty();
        assertThat(adminWrites).as("topic creation (ADR-0032) and the offset reset (ADR-0038) are the Admin writes")
                .containsExactlyInAnyOrder("AdminTopicCreator.java", "AdminKafkaSession.java");
        assertThat(ADMIN_WRITES.matcher(Files.readString(root.resolve(
                "io/github/sukhmanaulakh18/streamcore/controlplane/kafka/AdminKafkaSession.java")))
                .results().map(m -> m.group(1))).containsExactly("alterConsumerGroupOffsets");
        assertThat(offsetWriters).as("only the approved offset reset writes offsets")
                .containsExactly("OffsetResetService.java");
        String creator = Files.readString(root.resolve(
                "io/github/sukhmanaulakh18/streamcore/controlplane/kafka/AdminTopicCreator.java"));
        assertThat(ADMIN_WRITES.matcher(creator).results().map(m -> m.group(1))).containsExactly("createTopics");
    }

    /**
     * ADR-0020: the control plane's lab package reaches Kafka writes (the library creates and deletes topics and
     * produces records) only through {@code LabGateway}, whose single {@code target} method refuses a non-sandbox
     * cluster before it builds the connection. The 422 itself is tested in {@code LabApiTest}.
     */
    @Test
    void theLabLibraryIsReachedOnlyThroughTheGatewayAndOnlyForSandboxClusters() throws IOException {
        Path root = Path.of(System.getProperty("user.dir"), "src/main/java");
        List<String> libraryUsers = new ArrayList<>();
        List<String> kafkaInLabPackage = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String src = Files.readString(file);
                boolean inLab = root.relativize(file).toString().contains("/controlplane/lab/");
                if (src.matches("(?s).*\\b(LabRunner|LabCleanup)\\b.*")) {
                    libraryUsers.add(file.getFileName().toString());
                }
                if (inLab && src.contains("org.apache.kafka")) {
                    kafkaInLabPackage.add(file.getFileName().toString());
                }
            }
        }
        assertThat(libraryUsers).as("only the gateway names the lab runner or its cleanup").containsExactly("LabGateway.java");
        assertThat(kafkaInLabPackage).as("the lab package has no Kafka client of its own").isEmpty();

        String gateway = Files.readString(root.resolve(
                "io/github/sukhmanaulakh18/streamcore/controlplane/lab/LabGateway.java"));
        int target = gateway.indexOf("private Target target(");
        assertThat(target).isPositive();
        String body = gateway.substring(target);
        assertThat(body.indexOf("requireSandbox(")).as("target() checks the sandbox first").isPositive()
                .isLessThan(body.indexOf("clusters.connection("));
        assertThat(gateway).contains("!cluster.isSandbox()");
        // Both library calls take the target from that method and from nowhere else.
        assertThat(gateway).contains("LabRunner.run(request, target(workspaceId, clusterId)")
                .contains("LabCleanup.cleanupRun(target(workspaceId, clusterId)");
    }

    @Test
    void theScannerFindsAProducerInAnUnexpectedPlace() {
        assertThat(PRODUCER.matcher("new org.apache.kafka.clients.producer.KafkaProducer<>(p)").find()).isTrue();
        assertThat(ADMIN_WRITES.matcher("admin.deleteRecords(x)").find()).isTrue();
        assertThat(ADMIN_WRITES.matcher("admin.describeTopics(x)").find()).isFalse();
    }
}
