package io.github.sukhmanaulakh18.streamcore.controlplane.config;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Thresholds;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** All {@code streamcore.*} settings. Defaults here are the documented defaults. */
@ConfigurationProperties("streamcore")
public record StreamcoreProperties(
        @DefaultValue Clusters clusters,
        @DefaultValue Events events,
        @DefaultValue Kafka kafka,
        @DefaultValue Stream stream,
        @DefaultValue Auth auth,
        List<SeedCluster> seedClusters,
        String keyring,
        String keyringFile,
        @DefaultValue Crypto crypto,
        @DefaultValue Replay replay,
        @DefaultValue Lab lab,
        @DefaultValue Diagnostics diagnostics) {

    /**
     * {@code devKey} generates an in-memory key (local development only, never a default). {@code rewrap} re-wraps
     * every stored data key under the primary key and exits.
     */
    public record Crypto(@DefaultValue("false") boolean devKey, @DefaultValue("false") boolean rewrap) {}

    /** Never print the keyring. */
    @Override
    public String toString() {
        return "StreamcoreProperties[***]";
    }

    /**
     * A cluster registered in workspace {@code local} at startup if no cluster with that name exists. {@code sandbox}
     * (default false) marks it as a replay and lab target (ADR-0019); an existing cluster is never changed.
     */
    public record SeedCluster(String name, String bootstrapServers, @DefaultValue("false") boolean sandbox) {}

    /** Hosts a registered cluster may use (SSRF guard). Exact match, or {@code *.example.com} for subdomains. */
    public record Clusters(@DefaultValue({"localhost", "127.0.0.1", "kafka"}) List<String> allowedHosts) {}

    public record Events(
            @DefaultValue("4096") int previewBytes,
            @DefaultValue("5000") long scanDeadlineMs,
            @DefaultValue({"password", "passwd", "secret", "token", "accesstoken", "refreshtoken", "apikey",
                    "authorization", "cookie", "ssn", "creditcard", "cardnumber", "cvv", "pin", "privatekey",
                    "email", "emailaddress", "phone", "phonenumber", "address"})
                    List<String> redactFields) {}

    public record Kafka(
            @DefaultValue("5000") int requestTimeoutMs,
            @DefaultValue("8000") int defaultApiTimeoutMs,
            @DefaultValue("5000") int connectionTestTimeoutMs) {}

    /** Accounts, sessions and login protection (ADR-0016). */
    public record Auth(
            @DefaultValue("first-user-only") Registration registration,
            @DefaultValue("true") boolean secureCookie,
            @DefaultValue Session session,
            @DefaultValue RateLimit rateLimit,
            String setupToken,
            @DefaultValue Passkeys passkeys) {

        /** Never print the setup token. */
        @Override
        public String toString() {
            return "Auth[***]";
        }

        /** The configured one-time setup token without surrounding whitespace, or null when none is set. */
        public String configuredSetupToken() {
            return setupToken == null || setupToken.isBlank() ? null : setupToken.strip();
        }

        public enum Registration { FIRST_USER_ONLY, OPEN }

        /**
         * Passkeys as a second factor (ADR-0037): on only when both {@code rpId} and {@code origins} are set. The
         * origin is never taken from a request.
         */
        public record Passkeys(String rpId, List<String> origins, @DefaultValue("StreamCore") String rpName) {}

        public record Session(
                @DefaultValue("12h") Duration idleTimeout,
                @DefaultValue("7d") Duration absoluteTimeout) {}

        /** Failed-login limiter: after {@code maxFailures} in {@code window}, back off 2^(n-max) seconds, up to maxBackoff. */
        public record RateLimit(
                @DefaultValue("5") int maxFailures,
                @DefaultValue("15m") Duration window,
                @DefaultValue("15m") Duration maxBackoff,
                @DefaultValue("10000") int maxKeys) {}
    }

    /**
     * Replay planning and execution (ADR-0019). A running job holds a database lease of {@code lease}, renewed every
     * {@code renewEvery}; another worker may take the job over once the lease has expired. A running job notices a cancel
     * request within {@code cancelPoll}. Progress is saved after {@code checkpointRecords} records or
     * {@code checkpointInterval}. {@code planMaxScanned} bounds how many source records a dry run may read.
     */
    public record Replay(
            @DefaultValue("true") boolean workerEnabled,
            @DefaultValue("2") int workers,
            @DefaultValue("1s") Duration pollInterval,
            @DefaultValue("30s") Duration lease,
            @DefaultValue("10s") Duration renewEvery,
            @DefaultValue("1s") Duration cancelPoll,
            @DefaultValue("1000") int checkpointRecords,
            @DefaultValue("5s") Duration checkpointInterval,
            @DefaultValue("60s") Duration planDeadline,
            @DefaultValue("5000000") long planMaxScanned,
            @DefaultValue("1m") Duration sweepInterval,
            @DefaultValue("24h") Duration approvalWindow) {}

    /**
     * Reliability lab (ADR-0020). {@code effects*} are optional: unset, the lab uses the control plane's own database
     * in the {@code lab_effects} schema. {@code toxiproxy*} describe how the lab reaches Toxiproxy and how Toxiproxy
     * and the sample consumer reach each other; {@code toxiproxyUrl} unset means {@code dependency_failure} is unavailable.
     */
    public record Lab(
            @DefaultValue("1") int maxConcurrentRuns,
            String toxiproxyUrl,
            @DefaultValue("8666") int toxiproxyListenPort,
            @DefaultValue("127.0.0.1") String toxiproxyClientHost,
            @DefaultValue("0") int toxiproxyClientPort,
            @DefaultValue("host.docker.internal") String toxiproxyUpstreamHost,
            String effectsJdbcUrl,
            String effectsJdbcUser,
            String effectsJdbcPassword) {
        @Override
        public String toString() {
            return "Lab[***]";
        }
    }

    /**
     * Diagnostics (ADR-0023). A report takes two samples {@code window} apart (above 0, at most 30 s) and reads at most
     * {@code maxTopics} topics and {@code maxGroups} consumer groups. A finished report is deleted once it is older
     * than {@code retention} or beyond the {@code reportsPerCluster} newest of its cluster, unless a replay links to it.
     */
    public record Diagnostics(
            @DefaultValue("15s") Duration window,
            @DefaultValue("500") int maxTopics,
            @DefaultValue("200") int maxGroups,
            @DefaultValue Thresholds thresholds,
            @DefaultValue Model model,
            @DefaultValue("30d") Duration retention,
            @DefaultValue("100") int reportsPerCluster) {

        /**
         * The optional model (ADR-0023). The API key is not a property: it is read from {@code ANTHROPIC_API_KEY}.
         * {@code timeout} bounds one diagnosis; an unset {@code baseUrl} means the Claude API. {@code prices} are used
         * to estimate a report's cost; {@code dailyTokenBudget} is per workspace and UTC day, 0 meaning no limit.
         */
        public record Model(
                @DefaultValue("none") Provider provider,
                @DefaultValue("claude-opus-5-6") String model,
                @DefaultValue("medium") String effort,
                @DefaultValue("8") int maxTurns,
                @DefaultValue("16000") int maxTokens,
                @DefaultValue("120s") Duration timeout,
                @DefaultValue("true") boolean fallbacks,
                String baseUrl,
                @DefaultValue("2") int maxRetries,
                Map<String, Price> prices,
                @DefaultValue("0") long dailyTokenBudget) {

            public enum Provider { NONE, ANTHROPIC }

            /** Default prices and no budget. */
            public Model(Provider provider, String model, String effort, int maxTurns, int maxTokens, Duration timeout,
                    boolean fallbacks, String baseUrl, int maxRetries) {
                this(provider, model, effort, maxTurns, maxTokens, timeout, fallbacks, baseUrl, maxRetries, null, 0);
            }

            @ConstructorBinding
            public Model {
                // Configured prices add to, or replace, the built-in ones.
                Map<String, Price> all = new LinkedHashMap<>();
                all.put("claude-opus-5-6", Price.CLAUDE_OPUS_5_6);
                if (prices != null) {
                    all.putAll(prices);
                }
                prices = Map.copyOf(all);
                if (dailyTokenBudget < 0) {
                    throw new IllegalArgumentException(
                            "streamcore.diagnostics.model.daily-token-budget must be 0 (off) or more.");
                }
                if (model.isBlank()) {
                    throw new IllegalArgumentException("streamcore.diagnostics.model.model must not be blank.");
                }
                if (!List.of("low", "medium", "high", "xhigh", "max").contains(effort)) {
                    throw new IllegalArgumentException(
                            "streamcore.diagnostics.model.effort must be low, medium, high, xhigh or max.");
                }
                if (maxTurns < 1 || maxTurns > 16) {
                    throw new IllegalArgumentException("streamcore.diagnostics.model.max-turns must be 1 to 16.");
                }
                if (maxTokens < 1 || maxRetries < 0 || maxRetries > 2) {
                    throw new IllegalArgumentException(
                            "streamcore.diagnostics.model.max-tokens must be at least 1 and max-retries 0 to 2.");
                }
                // A report still RUNNING after 10 minutes counts as abandoned, and SDK retries repeat the timeout.
                if (!timeout.isPositive() || timeout.compareTo(Duration.ofMinutes(3)) > 0) {
                    throw new IllegalArgumentException(
                            "streamcore.diagnostics.model.timeout must be above 0 and at most 3m.");
                }
            }
        }

        /**
         * USD per million tokens. An estimate only: the built-in values are as of 2026-12; check
         * https://www.anthropic.com/pricing before relying on them.
         */
        public record Price(BigDecimal input, BigDecimal output, BigDecimal cacheRead, BigDecimal cacheWrite) {

            static final Price CLAUDE_OPUS_5_6 = new Price(new BigDecimal("4.00"), new BigDecimal("20.00"),
                    new BigDecimal("0.20"), new BigDecimal("5.00"));

            public Price {
                if (input == null || output == null || cacheRead == null || cacheWrite == null || input.signum() < 0
                        || output.signum() < 0 || cacheRead.signum() < 0 || cacheWrite.signum() < 0) {
                    throw new IllegalArgumentException("Each entry of streamcore.diagnostics.model.prices needs input,"
                            + " output, cache-read and cache-write, none below 0.");
                }
            }
        }

        public Diagnostics {
            if (window.isNegative() || window.isZero() || window.compareTo(Duration.ofSeconds(30)) > 0) {
                throw new IllegalArgumentException("streamcore.diagnostics.window must be above 0 and at most 30s.");
            }
            if (retention.isNegative() || retention.isZero()) {
                throw new IllegalArgumentException("streamcore.diagnostics.retention must be above 0.");
            }
            if (reportsPerCluster < 1) {
                throw new IllegalArgumentException("streamcore.diagnostics.reports-per-cluster must be 1 or more.");
            }
            if (maxTopics < 1 || maxGroups < 1) {
                throw new IllegalArgumentException("streamcore.diagnostics.max-topics and max-groups must be at least 1.");
            }
        }
    }

    /**
     * SSE streams: at most {@code maxStreams} open at once and {@code maxStreamsPerWorkspace} per workspace; a stream
     * ends after {@code timeoutSeconds} and the client reconnects.
     */
    public record Stream(
            @DefaultValue("16") int maxStreams,
            @DefaultValue("15") int keepAliveSeconds,
            @DefaultValue("4") int maxStreamsPerWorkspace,
            @DefaultValue("300") int timeoutSeconds) {}
}
