package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import java.util.List;

public record FetchResponse(long startOffset, long endOffset, List<FetchedRecord> records) implements Response {
    @Override public ApiKey apiKey() { return ApiKey.FETCH; }
}
