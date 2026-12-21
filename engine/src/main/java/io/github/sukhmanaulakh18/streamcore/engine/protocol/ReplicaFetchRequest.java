package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** A follower's fetch. {@code lastFetchedEpoch} is the epoch of its last record, -1 if its log is empty. */
public record ReplicaFetchRequest(int replicaId, String topic, int partition, long fetchOffset, int lastFetchedEpoch,
                                  int leaderEpoch, int maxBytes) implements Request {
    @Override public ApiKey apiKey() { return ApiKey.REPLICA_FETCH; }
}
