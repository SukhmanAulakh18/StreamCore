package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** committedOffset -1 means none committed. */
public record FetchOffsetResponse(long committedOffset, long lag) implements Response {
    @Override public ApiKey apiKey() { return ApiKey.FETCH_OFFSET; }
}
