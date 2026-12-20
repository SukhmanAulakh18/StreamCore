package io.github.sukhmanaulakh18.streamcore.lab;

import java.net.URI;
import java.util.Map;

/**
 * Where a run happens: a sandbox Kafka cluster, a PostgreSQL database for the effects table, and optionally a
 * Toxiproxy. The caller must make sure the cluster is a sandbox (ADR-0019): the lab creates and deletes topics.
 *
 * @param kafkaProperties opaque Kafka client properties (security settings) passed to every client
 * @param toxiproxy       null when no Toxiproxy is configured; {@code dependency_failure} is then unavailable
 */
public record Target(String bootstrapServers, Map<String, String> kafkaProperties, String jdbcUrl, String jdbcUser,
        String jdbcPassword, Toxiproxy toxiproxy) {

    /**
     * @param apiUrl       the Toxiproxy HTTP API, for example http://127.0.0.1:8474
     * @param listenPort   the port the lab's proxy listens on inside the Toxiproxy container
     * @param clientHost   host the order processor uses to reach that port (127.0.0.1 with Compose)
     * @param clientPort   port the order processor uses (the published port; equals listenPort with Compose)
     * @param upstreamHost host name of the machine running the lab, as seen from the Toxiproxy container
     *                     (host.docker.internal with Compose)
     */
    public record Toxiproxy(URI apiUrl, int listenPort, String clientHost, int clientPort, String upstreamHost) {}

    public Target {
        kafkaProperties = Map.copyOf(kafkaProperties);
    }

    @Override
    public String toString() {
        return "Target[bootstrapServers=" + bootstrapServers + ", jdbcUrl=" + jdbcUrl + ", toxiproxy="
                + (toxiproxy != null) + "]";
    }
}
