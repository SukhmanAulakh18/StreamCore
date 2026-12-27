package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.replication.LeaderEpochCache;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class ReplicaFetcherTest {

    @TempDir
    Path dir;

    /** Network errors are not disk errors: the fetcher keeps reconnecting and the replica is not failed. */
    @Test
    void aLeaderThatDropsEveryConnectionIsRetried() throws Exception {
        ClusterConfig.Peer self = new ClusterConfig.Peer(0, "127.0.0.1", 1, 2, 3);
        ClusterConfig config = new ClusterConfig(0, List.of(self), dir.resolve("raft"), Duration.ofSeconds(3),
                Duration.ofMillis(500), Duration.ofSeconds(10), 1, 1000);
        AtomicInteger accepted = new AtomicInteger();
        try (ServerSocket leader = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                Log log = Log.open(dir.resolve("p"), LogConfig.defaults())) {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    while (true) {
                        leader.accept().close();
                        accepted.incrementAndGet();
                    }
                } catch (IOException closed) {
                    // end of test
                }
            });
            log.append("k".getBytes(), "v".getBytes()); // so the first request is a reconcile over the network
            LeaderEpochCache epochs = LeaderEpochCache.open(dir.resolve("p"));
            epochs.assign(0, 0);
            PartitionReplica r = new PartitionReplica(new TopicPartition("t", 0), 0, 1, log, epochs, 0);
            long gen = r.becomeFollower(1, 0, List.of(0, 1), List.of(0, 1));
            ReplicaManager manager = new ReplicaManager(config, null, null, null, dir);
            ReplicaFetcher fetcher = new ReplicaFetcher(manager, r,
                    new ClusterConfig.Peer(1, "127.0.0.1", 4, leader.getLocalPort(), 5), 0, gen);
            Thread thread = Thread.ofPlatform().daemon().start(fetcher);
            try {
                ClusterHarness.await("three attempts", Duration.ofSeconds(20), () -> accepted.get() >= 3);
                assertThat(r.failed()).isFalse();
                assertThat(thread.isAlive()).isTrue();
            } finally {
                fetcher.cancel();
                thread.join(10_000);
            }
        }
    }
}
