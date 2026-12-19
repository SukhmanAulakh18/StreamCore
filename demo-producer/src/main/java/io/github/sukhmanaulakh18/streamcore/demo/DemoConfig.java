package io.github.sukhmanaulakh18.streamcore.demo;

import java.util.Map;

/** Settings read from the environment. */
public record DemoConfig(String bootstrap, int rate, long seed) {

    public DemoConfig {
        if (rate < 1) {
            throw new IllegalArgumentException("DEMO_RATE must be at least 1");
        }
    }

    public static DemoConfig fromEnv(Map<String, String> env) {
        return new DemoConfig(
                env.getOrDefault("KAFKA_BOOTSTRAP", "localhost:9094"),
                Integer.parseInt(env.getOrDefault("DEMO_RATE", "20")),
                Long.parseLong(env.getOrDefault("DEMO_SEED", "42")));
    }
}
