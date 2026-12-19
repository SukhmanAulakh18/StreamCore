package io.github.sukhmanaulakh18.streamcore.controlplane.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** All {@code streamcore.*} settings. Defaults here are the documented defaults. */
@ConfigurationProperties("streamcore")
public record StreamcoreProperties(
        @DefaultValue Clusters clusters,
        @DefaultValue Events events,
        @DefaultValue Kafka kafka,
        @DefaultValue Stream stream,
        List<SeedCluster> seedClusters) {

    /** A cluster registered in workspace {@code local} at startup if no cluster with that name exists. */
    public record SeedCluster(String name, String bootstrapServers) {}

    /** Hosts a registered cluster may use (SSRF guard). Exact match, or {@code *.example.com} for subdomains. */
    public record Clusters(@DefaultValue({"localhost", "127.0.0.1", "kafka"}) List<String> allowedHosts) {}

    public record Events(
            @DefaultValue("4096") int previewBytes,
            @DefaultValue("5000") long scanDeadlineMs,
            @DefaultValue({"password", "passwd", "secret", "token", "accesstoken", "refreshtoken", "apikey",
                    "authorization", "cookie", "ssn", "creditcard", "cardnumber", "cvv", "pin", "privatekey"})
                    List<String> redactFields) {}

    public record Kafka(
            @DefaultValue("5000") int requestTimeoutMs,
            @DefaultValue("8000") int defaultApiTimeoutMs,
            @DefaultValue("5000") int connectionTestTimeoutMs) {}

    public record Stream(
            @DefaultValue("16") int maxStreams,
            @DefaultValue("15") int keepAliveSeconds) {}
}
