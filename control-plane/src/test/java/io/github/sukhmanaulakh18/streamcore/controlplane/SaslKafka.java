package io.github.sukhmanaulakh18.streamcore.controlplane;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.ScramCredentialInfo;
import org.apache.kafka.clients.admin.ScramMechanism;
import org.apache.kafka.clients.admin.UserScramCredentialUpsertion;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

/**
 * A single-node KRaft broker with a PLAINTEXT listener (used only by the test to create the SCRAM user and data) and a
 * SASL_PLAINTEXT listener that accepts SCRAM-SHA-512. Ports are fixed on the host so the advertised addresses are right.
 */
final class SaslKafka {

    static final String USER = "scram-user";
    /** Quotes and backslashes on purpose: the whole path from the API to the JAAS string must survive them. */
    static final String PASSWORD = "p\"a\\ss'w;ord=\\\"1";

    private static SaslKafka instance;

    private final GenericContainer<?> container;
    final int plainPort;
    final int saslPort;

    private SaslKafka() {
        plainPort = freePort();
        saslPort = freePort();
        container = new GenericContainer<>("apache/kafka:4.4.0")
                .withEnv("KAFKA_OPTS", "-Djava.security.auth.login.config=/tmp/jaas.conf")
                .withEnv("KAFKA_NODE_ID", "1")
                .withEnv("KAFKA_PROCESS_ROLES", "broker,controller")
                .withEnv("KAFKA_LISTENERS", "PLAINTEXT://:" + plainPort + ",SASL://:" + saslPort + ",CONTROLLER://:9094")
                .withEnv("KAFKA_ADVERTISED_LISTENERS", "PLAINTEXT://localhost:" + plainPort + ",SASL://localhost:" + saslPort)
                .withEnv("KAFKA_LISTENER_SECURITY_PROTOCOL_MAP", "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT,SASL:SASL_PLAINTEXT")
                .withEnv("KAFKA_INTER_BROKER_LISTENER_NAME", "PLAINTEXT")
                .withEnv("KAFKA_CONTROLLER_LISTENER_NAMES", "CONTROLLER")
                .withEnv("KAFKA_CONTROLLER_QUORUM_VOTERS", "1@localhost:9094")
                .withEnv("KAFKA_SASL_ENABLED_MECHANISMS", "SCRAM-SHA-512")
                .withEnv("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "1")
                .withEnv("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR", "1")
                .withEnv("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR", "1")
                .withEnv("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0")
                .withCopyToContainer(Transferable.of(
                        "KafkaServer {\n    org.apache.kafka.common.security.scram.ScramLoginModule required;\n};\n"
                                .getBytes(StandardCharsets.UTF_8), 0644), "/tmp/jaas.conf")
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPortBindings(
                        new PortBinding(Ports.Binding.bindPort(plainPort), new ExposedPort(plainPort)),
                        new PortBinding(Ports.Binding.bindPort(saslPort), new ExposedPort(saslPort))))
                .withExposedPorts(plainPort, saslPort)
                .waitingFor(Wait.forLogMessage(".*Transition from STARTING to STARTED.*BrokerServer.*\\n", 1));
        container.start();
        createUser();
    }

    static synchronized SaslKafka get() {
        if (instance == null) {
            instance = new SaslKafka();
        }
        return instance;
    }

    String saslBootstrap() {
        return "localhost:" + saslPort;
    }

    private Properties plain() {
        Properties p = new Properties();
        p.put("bootstrap.servers", "localhost:" + plainPort);
        return p;
    }

    private void createUser() {
        try (Admin admin = Admin.create(plain())) {
            admin.alterUserScramCredentials(List.of(new UserScramCredentialUpsertion(
                    USER, new ScramCredentialInfo(ScramMechanism.SCRAM_SHA_512, 4096), PASSWORD))).all().get();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    void createTopicWithRecord(String topic, String key, String value) {
        try (Admin admin = Admin.create(plain())) {
            admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
        Properties p = plain();
        p.put("key.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        p.put("value.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(p)) {
            producer.send(new ProducerRecord<>(topic, key, value)).get();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
