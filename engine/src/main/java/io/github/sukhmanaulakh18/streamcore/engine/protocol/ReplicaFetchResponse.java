package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import java.util.List;

/** {@code boundaries} list each epoch that starts within {@code records} (ascending, first record's epoch included). */
public record ReplicaFetchResponse(long highWatermark, long logStartOffset, List<EpochBoundary> boundaries,
                                   List<FetchedRecord> records) implements Response {
    @Override public ApiKey apiKey() { return ApiKey.REPLICA_FETCH; }
}
