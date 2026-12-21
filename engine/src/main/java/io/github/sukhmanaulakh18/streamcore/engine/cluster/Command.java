package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;

/** A controller command: one Raft log entry. Binary form: version byte, type byte, fields (big endian). */
public sealed interface Command {
    int VERSION = 1;

    record RegisterNode(int node) implements Command {}

    record CreateTopic(String name, int partitions, int replicationFactor) implements Command {}

    /** {@code newLeader == -1} leaves the partition without a leader. */
    record ElectLeader(String topic, int partition, int newLeader, int expectedEpoch) implements Command {}

    record ChangeIsr(String topic, int partition, List<Integer> newIsr, int leaderEpoch, int requester)
            implements Command {
        public ChangeIsr {
            newIsr = List.copyOf(newIsr);
        }
    }

    default byte[] encode() {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bos);
            out.writeByte(VERSION);
            switch (this) {
                case RegisterNode r -> {
                    out.writeByte(1);
                    out.writeInt(r.node());
                }
                case CreateTopic t -> {
                    out.writeByte(2);
                    out.writeUTF(t.name());
                    out.writeInt(t.partitions());
                    out.writeInt(t.replicationFactor());
                }
                case ElectLeader e -> {
                    out.writeByte(3);
                    out.writeUTF(e.topic());
                    out.writeInt(e.partition());
                    out.writeInt(e.newLeader());
                    out.writeInt(e.expectedEpoch());
                }
                case ChangeIsr c -> {
                    out.writeByte(4);
                    out.writeUTF(c.topic());
                    out.writeInt(c.partition());
                    ClusterView.writeInts(out, c.newIsr());
                    out.writeInt(c.leaderEpoch());
                    out.writeInt(c.requester());
                }
            }
            out.flush();
            return bos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static Command decode(byte[] bytes) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        int v = in.readUnsignedByte();
        if (v != VERSION) throw new IOException("unsupported command version " + v);
        int type = in.readUnsignedByte();
        return switch (type) {
            case 1 -> new RegisterNode(in.readInt());
            case 2 -> new CreateTopic(in.readUTF(), in.readInt(), in.readInt());
            case 3 -> new ElectLeader(in.readUTF(), in.readInt(), in.readInt(), in.readInt());
            case 4 -> {
                String topic = in.readUTF();
                int partition = in.readInt();
                List<Integer> isr = ClusterView.readInts(in);
                yield new ChangeIsr(topic, partition, isr, in.readInt(), in.readInt());
            }
            default -> throw new IOException("unknown command type " + type);
        };
    }
}
