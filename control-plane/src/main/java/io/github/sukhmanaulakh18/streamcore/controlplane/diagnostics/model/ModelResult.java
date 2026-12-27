package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import java.math.BigDecimal;

/**
 * What a model call produced. {@code model} is the model id that served the last response (the requested one if there
 * was none); {@code requestedModel} is set only when the two differ. {@code inputTokens} are the uncached ones: the
 * tokens written to and read from the prompt cache are counted apart. {@code estimatedCostUsd} is null when there was
 * no response or a serving model has no configured price. {@code outcome} is null when no model is configured.
 * {@code error} is fixed text, never an exception message.
 */
public record ModelResult(
        Status status, String provider, String model, String requestedModel, String effort, int turns, int toolCalls,
        long inputTokens, long outputTokens, long cacheCreationInputTokens, long cacheReadInputTokens,
        String stopReason, long latencyMs, BigDecimal estimatedCostUsd, Outcome outcome, Diagnosis diagnosis,
        String error) {

    public enum Status { OK, REFUSED, FAILED, SKIPPED, SKIPPED_BUDGET }

    /** How one run of the model ended, as counted in the metrics. */
    public enum Outcome { OK, REFUSAL, SCHEMA_FAILED, MAX_TOKENS, TIMEOUT, ERROR, SKIPPED_BUDGET }

    static ModelResult notConfigured() {
        return new ModelResult(Status.SKIPPED, null, null, null, null, 0, 0, 0, 0, 0, 0, null, 0, null, null, null,
                null);
    }
}
