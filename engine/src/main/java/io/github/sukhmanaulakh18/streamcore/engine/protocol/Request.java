package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** A decoded request body. Byte arrays inside requests are not copied. */
public sealed interface Request
        permits HealthRequest, MetadataRequest, CreateTopicRequest, ProduceRequest, FetchRequest,
                CommitOffsetRequest, FetchOffsetRequest, ReplicaFetchRequest, OffsetForLeaderEpochRequest {
    ApiKey apiKey();
}
