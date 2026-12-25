package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.ratis.client.RaftClient;
import org.apache.ratis.client.RaftClientConfigKeys;
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.protocol.ClientId;
import org.apache.ratis.protocol.RaftClientReply;
import org.apache.ratis.protocol.RaftGroup;
import org.apache.ratis.retry.RetryPolicies;
import org.apache.ratis.util.TimeDuration;

/**
 * A node's handle to the controller (the Raft leader). Commands are Raft writes; heartbeats are read-only
 * queries that do not touch the log. Ratis finds the leader and follows leader changes itself.
 */
public final class ControllerClient implements Closeable {
    /** Outcome of a command: committed and applied, or committed but rejected by the state machine. */
    /** {@code logIndex} is where the command sits in the metadata log. */
    public record Reply(boolean accepted, String reason, long logIndex) {}

    private final RaftClient commands;
    private final RaftClient heartbeats;

    ControllerClient(RaftGroup group, RaftProperties base, UUID clientUuid) {
        this.commands = build(group, base, clientUuid, 60, 100, 10_000);
        this.heartbeats = build(group, base, new UUID(clientUuid.getMostSignificantBits(), clientUuid.getLeastSignificantBits() + 1), 2, 50, 1_500);
    }

    private static RaftClient build(RaftGroup group, RaftProperties base, UUID id, int retries, long sleepMs, long timeoutMs) {
        RaftProperties props = new RaftProperties(base);
        RaftClientConfigKeys.Rpc.setRequestTimeout(props, TimeDuration.valueOf(timeoutMs, TimeUnit.MILLISECONDS));
        return RaftClient.newBuilder()
                .setProperties(props)
                .setRaftGroup(group)
                .setClientId(ClientId.valueOf(id))
                .setRetryPolicy(RetryPolicies.retryUpToMaximumCountWithFixedSleep(
                        retries, TimeDuration.valueOf(sleepMs, TimeUnit.MILLISECONDS)))
                .build();
    }

    /** Commits {@code c} and returns what the state machine said. Throws if no majority commits it in time. */
    public Reply send(Command c) throws IOException {
        RaftClientReply r = commands.io().send(org.apache.ratis.protocol.Message.valueOf(
                org.apache.ratis.thirdparty.com.google.protobuf.ByteString.copyFrom(c.encode())));
        if (!r.isSuccess()) throw new IOException("controller command failed: " + r);
        byte[] b = r.getMessage().getContent().toByteArray();
        return new Reply(b.length > 0 && b[0] == 1, new String(b, 1, Math.max(0, b.length - 1), StandardCharsets.UTF_8), r.getLogIndex());
    }

    /** Heartbeat to the current Raft leader; read-only query, nothing is written to the Raft log. */
    public void heartbeat(int node) throws IOException {
        RaftClientReply r = heartbeats.io().sendReadOnly(ControllerStateMachine.heartbeat(node));
        if (!r.isSuccess()) throw new IOException("heartbeat failed: " + r);
    }

    @Override
    public void close() throws IOException {
        try {
            commands.close();
        } finally {
            heartbeats.close();
        }
    }

}
