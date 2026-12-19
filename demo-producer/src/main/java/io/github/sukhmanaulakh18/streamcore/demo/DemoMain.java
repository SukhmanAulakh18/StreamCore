package io.github.sukhmanaulakh18.streamcore.demo;

import java.time.Duration;

/** Entry point: creates the topics, then produces and consumes until SIGTERM. */
public final class DemoMain {

    private DemoMain() {}

    public static void main(String[] args) throws InterruptedException {
        DemoConfig config = DemoConfig.fromEnv(System.getenv());
        DemoApp app = new DemoApp(config);
        try {
            app.start(Duration.ofMinutes(2));
        } catch (IllegalStateException e) {
            System.err.println("demo-producer: " + e.getMessage());
            System.exit(1);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(app::close, "shutdown"));
        System.out.println("demo-producer started: bootstrap=" + config.bootstrap() + " rate=" + config.rate() + "/s");
    }
}
