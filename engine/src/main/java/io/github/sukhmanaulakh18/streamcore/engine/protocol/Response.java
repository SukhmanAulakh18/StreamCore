package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** A decoded response body. Byte arrays inside responses are not copied. */
public sealed interface Response
        permits HealthResponse, MetadataResponse, CreateTopicResponse, ProduceResponse, FetchResponse,
                CommitOffsetResponse, FetchOffsetResponse, ReplicaFetchResponse, OffsetForLeaderEpochResponse {
    ApiKey apiKey();
}
