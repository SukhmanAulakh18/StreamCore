package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import java.util.List;

public record MetadataResponse(List<TopicMetadata> topics) implements Response {
    @Override public ApiKey apiKey() { return ApiKey.METADATA; }
}
