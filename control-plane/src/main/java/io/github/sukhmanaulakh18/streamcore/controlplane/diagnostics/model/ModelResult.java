package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

/**
 * What a model call produced. {@code model} is the model id that served the last response (the requested one if there
 * was none); {@code requestedModel} is set only when the two differ. {@code error} is fixed text, never an exception
 * message.
 */
public record ModelResult(
        Status status, String provider, String model, String requestedModel, int turns, int toolCalls, long inputTokens,
        long outputTokens, String stopReason, Diagnosis diagnosis, String error) {

    public enum Status { OK, REFUSED, FAILED, SKIPPED }

    static ModelResult notConfigured() {
        return new ModelResult(Status.SKIPPED, null, null, null, 0, 0, 0, 0, null, null, null);
    }
}
