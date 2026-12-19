package io.github.sukhmanaulakh18.streamcore.engine.broker;

import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;

public record BrokerConfig(LogConfig logConfig, int maxPartitionsPerTopic) {
    public BrokerConfig {
        if (logConfig == null) throw new IllegalArgumentException("logConfig is required");
        if (maxPartitionsPerTopic < 1 || maxPartitionsPerTopic > 10_000) {
            throw new IllegalArgumentException("maxPartitionsPerTopic must be in [1, 10000]");
        }
    }

    public static BrokerConfig defaults() {
        return new BrokerConfig(LogConfig.defaults(), 1024);
    }

    public BrokerConfig withLogConfig(LogConfig v) {
        return new BrokerConfig(v, maxPartitionsPerTopic);
    }

    public BrokerConfig withMaxPartitionsPerTopic(int v) {
        return new BrokerConfig(logConfig, v);
    }
}
