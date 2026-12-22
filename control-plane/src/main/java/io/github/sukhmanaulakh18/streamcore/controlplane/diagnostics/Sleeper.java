package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import java.time.Duration;

/** Waits between the two samples; replaced in tests so they do not sleep. */
@FunctionalInterface
interface Sleeper {
    void sleep(Duration duration) throws InterruptedException;
}
