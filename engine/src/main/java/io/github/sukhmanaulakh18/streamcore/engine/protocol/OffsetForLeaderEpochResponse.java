package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** {@code epoch} -1 / {@code endOffset} -1 when the leader has no answer (UNDEFINED). */
public record OffsetForLeaderEpochResponse(int epoch, long endOffset) implements Response {
    @Override public ApiKey apiKey() { return ApiKey.OFFSET_FOR_LEADER_EPOCH; }
}
