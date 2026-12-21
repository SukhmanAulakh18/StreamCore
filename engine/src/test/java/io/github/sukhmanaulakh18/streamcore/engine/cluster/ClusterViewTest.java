package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class ClusterViewTest {
    private static ClusterView withTopic() {
        ClusterView v = ClusterView.EMPTY;
        for (int n = 0; n < 3; n++) v = v.apply(new Command.RegisterNode(n)).view();
        return v.apply(new Command.CreateTopic("t", 3, 3)).view();
    }

    @Test
    void createTopicAssignsReplicasRoundRobinWithFirstReplicaAsLeader() {
        ClusterView v = withTopic();
        ClusterView.TopicInfo t = v.topics().get("t");
        assertThat(t.partitions()).hasSize(3);
        for (int p = 0; p < 3; p++) {
            ClusterView.PartitionInfo info = t.partitions().get(p);
            assertThat(info.replicas()).hasSize(3).doesNotHaveDuplicates();
            assertThat(info.leader()).isEqualTo(info.replicas().get(0));
            assertThat(info.leaderEpoch()).isZero();
            assertThat(info.isr()).isEqualTo(info.replicas());
        }
        // leaders rotate: three partitions, three distinct leaders
        assertThat(t.partitions().stream().map(ClusterView.PartitionInfo::leader).distinct()).hasSize(3);
    }

    @Test
    void createTopicIsRejectedWhenItExistsOrNodesAreMissing() {
        ClusterView v = withTopic();
        assertThat(v.apply(new Command.CreateTopic("t", 1, 1)).accepted()).isFalse();
        assertThat(v.apply(new Command.CreateTopic("u", 1, 4)).accepted()).isFalse();
        assertThat(ClusterView.EMPTY.apply(new Command.CreateTopic("u", 1, 1)).accepted()).isFalse();
    }

    @Test
    void electLeaderWithStaleEpochIsRejectedAndChangesNothing() {
        ClusterView v = withTopic();
        ClusterView.PartitionInfo p = v.partition("t", 0);
        int next = p.replicas().get(1);
        ClusterView.Applied ok = v.apply(new Command.ElectLeader("t", 0, next, 0));
        assertThat(ok.accepted()).isTrue();
        ClusterView.PartitionInfo after = ok.view().partition("t", 0);
        assertThat(after.leader()).isEqualTo(next);
        assertThat(after.leaderEpoch()).isEqualTo(1);
        assertThat(after.isr()).doesNotContain(p.leader()).contains(next); // old leader leaves the ISR

        ClusterView.Applied stale = ok.view().apply(new Command.ElectLeader("t", 0, p.leader(), 0));
        assertThat(stale.accepted()).isFalse();
        assertThat(stale.view()).isSameAs(ok.view());
    }

    @Test
    void electLeaderRequiresIsrMemberAndAllowsNoLeaderKeepingIsr() {
        ClusterView v = withTopic();
        ClusterView.PartitionInfo p = v.partition("t", 0);
        ClusterView a = v.apply(new Command.ElectLeader("t", 0, p.replicas().get(1), 0)).view();
        // the old leader is no longer in the ISR, so it cannot be elected back
        assertThat(a.apply(new Command.ElectLeader("t", 0, p.leader(), 1)).accepted()).isFalse();
        ClusterView none = a.apply(new Command.ElectLeader("t", 0, -1, 1)).view();
        ClusterView.PartitionInfo np = none.partition("t", 0);
        assertThat(np.leader()).isEqualTo(-1);
        assertThat(np.leaderEpoch()).isEqualTo(2);
        assertThat(np.isr()).isEqualTo(a.partition("t", 0).isr());
    }

    @Test
    void changeIsrChecksEpochRequesterLeaderAndSubset() {
        ClusterView v = withTopic();
        ClusterView.PartitionInfo p = v.partition("t", 0);
        int leader = p.leader();
        int other = p.replicas().get(1);
        assertThat(v.apply(new Command.ChangeIsr("t", 0, List.of(leader), 0, leader)).accepted()).isTrue();
        assertThat(v.apply(new Command.ChangeIsr("t", 0, List.of(leader), 5, leader)).accepted()).as("stale epoch").isFalse();
        assertThat(v.apply(new Command.ChangeIsr("t", 0, List.of(leader), 0, other)).accepted()).as("not the leader").isFalse();
        assertThat(v.apply(new Command.ChangeIsr("t", 0, List.of(other), 0, leader)).accepted()).as("leader missing").isFalse();
        assertThat(v.apply(new Command.ChangeIsr("t", 0, List.of(leader, 99), 0, leader)).accepted()).as("not replicas").isFalse();
        assertThat(v.apply(new Command.ChangeIsr("t", 0, List.of(), 0, leader)).accepted()).as("empty").isFalse();
    }

    @Test
    void commandsRoundTripThroughTheCodec() throws IOException {
        List<Command> all = List.of(new Command.RegisterNode(4), new Command.CreateTopic("x", 3, 2),
                new Command.ElectLeader("x", 1, -1, 7), new Command.ChangeIsr("x", 2, List.of(1, 2), 3, 1));
        for (Command c : all) assertThat(Command.decode(c.encode())).isEqualTo(c);
    }

    @Test
    void snapshotRoundTripsTheWholeState() throws IOException {
        ClusterView v = withTopic().apply(new Command.ElectLeader("t", 1, withTopic().partition("t", 1).replicas().get(2), 0)).view();
        assertThat(ClusterView.fromSnapshot(v.toSnapshot())).isEqualTo(v);
        assertThat(ClusterView.fromSnapshot(ClusterView.EMPTY.toSnapshot())).isEqualTo(ClusterView.EMPTY);
    }

    @Test
    void sameCommandsGiveTheSameView() {
        assertThat(withTopic()).isEqualTo(withTopic());
    }
}
