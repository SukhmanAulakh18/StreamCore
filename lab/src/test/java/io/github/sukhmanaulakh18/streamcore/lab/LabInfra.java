package io.github.sukhmanaulakh18.streamcore.lab;

import java.net.URI;
import java.util.Map;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Kafka, PostgreSQL and Toxiproxy containers shared by the integration tests of one JVM. */
final class LabInfra {
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");
    static final GenericContainer<?> TOXIPROXY = new GenericContainer<>(
            System.getProperty("lab.toxiproxy.image", "ghcr.io/shopify/toxiproxy:2.12.0@sha256:9378ed52a28bc50edc1350f936f518f31fa95f0d15917d6eb40b8e376d1a214e"))
            .withExposedPorts(8474, 8666)
            .withExtraHost("host.docker.internal", "host-gateway")
            .waitingFor(Wait.forHttp("/version").forPort(8474));

    private static boolean started;

    private LabInfra() {}

    static synchronized void start() {
        if (!started) {
            KAFKA.start();
            POSTGRES.start();
            TOXIPROXY.start();
            started = true;
        }
    }

    static Target target() {
        start();
        return new Target(KAFKA.getBootstrapServers(), Map.of(), POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword(),
                new Target.Toxiproxy(URI.create("http://" + TOXIPROXY.getHost() + ":" + TOXIPROXY.getMappedPort(8474)),
                        8666, TOXIPROXY.getHost(), TOXIPROXY.getMappedPort(8666), "host.docker.internal"));
    }

    static Target targetWithoutToxiproxy() {
        Target t = target();
        return new Target(t.bootstrapServers(), t.kafkaProperties(), t.jdbcUrl(), t.jdbcUser(), t.jdbcPassword(), null);
    }
}
