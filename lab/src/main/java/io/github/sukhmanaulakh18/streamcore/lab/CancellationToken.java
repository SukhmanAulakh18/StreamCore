package io.github.sukhmanaulakh18.streamcore.lab;

/** Lets the caller stop a run. The runner checks it often and cleans up before it gives up. */
public final class CancellationToken {
    public static final CancellationToken NONE = new CancellationToken();

    private volatile boolean cancelled;

    public void cancel() {
        cancelled = true;
    }

    public boolean isCancelled() {
        return cancelled;
    }
}
