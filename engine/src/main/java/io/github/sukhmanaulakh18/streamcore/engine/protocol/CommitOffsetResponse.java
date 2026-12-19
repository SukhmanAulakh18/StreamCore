package io.github.sukhmanaulakh18.streamcore.engine.protocol;

public record CommitOffsetResponse() implements Response {
    @Override public ApiKey apiKey() { return ApiKey.COMMIT_OFFSET; }
}
