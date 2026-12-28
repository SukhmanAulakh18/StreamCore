package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code streamcore.webhooks.*} (docs/webhooks.md). {@code allowedHosts} are the hosts a webhook may use (none by
 * default; same matching as the cluster list, and separate from it). {@code allowHttp} is for tests and local development and is refused
 * in production. {@code allowPrivateAddresses} lets a webhook reach loopback and private addresses; link-local and cloud
 * metadata addresses stay blocked. A failed delivery waits the next entry of {@code retrySchedule}; after the last one it
 * is marked failed. {@code batchSize} is how many deliveries one workspace gets per poll.
 */
@ConfigurationProperties("streamcore.webhooks")
public record WebhookProperties(
        @DefaultValue List<String> allowedHosts,
        @DefaultValue("false") boolean allowHttp,
        @DefaultValue("false") boolean allowPrivateAddresses,
        @DefaultValue("true") boolean workerEnabled,
        @DefaultValue("5s") Duration pollInterval,
        @DefaultValue("20") int batchSize,
        @DefaultValue({"30s", "2m", "10m", "1h", "6h"}) List<Duration> retrySchedule,
        @DefaultValue("5s") Duration connectTimeout,
        @DefaultValue("10s") Duration requestTimeout,
        @DefaultValue("10") int maxEndpointsPerWorkspace) {}
