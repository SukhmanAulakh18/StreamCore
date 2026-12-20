package io.github.sukhmanaulakh18.streamcore.lab;

/** Receives one-line progress messages. Never receives credentials. */
@FunctionalInterface
public interface ProgressListener {
    ProgressListener NONE = (phase, message) -> {};

    void onProgress(String phase, String message);
}
