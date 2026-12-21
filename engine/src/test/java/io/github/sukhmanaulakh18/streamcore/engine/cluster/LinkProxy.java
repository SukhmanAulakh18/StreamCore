package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.ratis.proto.netty.NettyProtos.RaftNettyServerRequestProto;
import org.apache.ratis.thirdparty.com.google.protobuf.ByteString;
import org.apache.ratis.thirdparty.com.google.protobuf.Descriptors.FieldDescriptor;
import org.apache.ratis.thirdparty.com.google.protobuf.Message;

/**
 * Test-only TCP proxy in front of one node's Raft port. Peers are told to connect to the proxy's port; the
 * proxy forwards to the node's real port. Nodes have a single address in the Raft group, so the sender of
 * a connection is found by reading the requestor id of its first Ratis frame (a peer id "n3", or a client id
 * made by {@link ClusterNode#clientUuid}). Traffic of a blocked directed link is stalled, not lost: bytes
 * wait inside the proxy until the link heals, like a TCP connection behind a dead route. Stalled Raft RPCs
 * time out and are retried by Ratis, which is what a partition looks like to it.
 *
 * <p>Fidelity limits: only the Raft traffic is proxied (replication traffic comes with 7.3 through the same
 * class); a stalled link never delivers a reset; there is no delay or reorder injection yet.
 */
final class LinkProxy implements Closeable {
    private final int targetNode;
    private volatile int targetPort;
    private final LinkFilter filter;
    private final ServerSocket listener;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    LinkProxy(int targetNode, int targetPort, LinkFilter filter) throws IOException {
        this.targetNode = targetNode;
        this.targetPort = targetPort;
        this.filter = filter;
        this.listener = new ServerSocket();
        listener.setReuseAddress(true);
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread.ofPlatform().daemon().name("link-proxy-accept-" + targetNode).start(this::acceptLoop);
    }

    void retarget(int port) {
        this.targetPort = port;
    }

    int port() {
        return listener.getLocalPort();
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket in = listener.accept();
                sockets.add(in);
                Thread.ofVirtual().start(() -> serve(in));
            } catch (IOException e) {
                return;
            }
        }
    }

    private void serve(Socket in) {
        Socket out = null;
        try {
            in.setTcpNoDelay(true);
            InputStream cin = in.getInputStream();
            byte[] first = readFirstFrame(cin);
            int sender = first == null ? -1 : senderOf(first);
            out = new Socket();
            out.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), targetPort), 1000);
            out.setTcpNoDelay(true);
            sockets.add(out);
            final Socket target = out;
            OutputStream tout = target.getOutputStream();
            if (first != null) {
                awaitOpen(sender, targetNode);
                tout.write(first);
                tout.flush();
            }
            Thread.ofVirtual().start(() -> pump(target, in, targetNode, sender));
            pump(in, target, sender, targetNode);
        } catch (IOException | InterruptedException e) {
            // peer or target went away
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
    }

    /** Copies bytes src to dst; a chunk is held back while the directed link from -> to is blocked. */
    private void pump(Socket src, Socket dst, int from, int to) {
        byte[] buf = new byte[16 * 1024];
        try {
            InputStream in = src.getInputStream();
            OutputStream out = dst.getOutputStream();
            int n;
            while ((n = in.read(buf)) >= 0) {
                awaitOpen(from, to);
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException | InterruptedException e) {
            // closed
        } finally {
            closeQuietly(src);
            closeQuietly(dst);
        }
    }

    private void awaitOpen(int from, int to) throws InterruptedException {
        while (!closed && filter.isBlocked(from, to)) Thread.sleep(10);
    }

    /** Reads one varint-length-prefixed frame (raw bytes, prefix included), or null if it is not one. */
    private static byte[] readFirstFrame(InputStream in) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        int len = 0;
        int shift = 0;
        while (true) {
            int b = in.read();
            if (b < 0) return raw.size() == 0 ? null : raw.toByteArray();
            raw.write(b);
            len |= (b & 0x7f) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
            if (shift > 28) return raw.toByteArray();
        }
        if (len < 0 || len > 64 << 20) return raw.toByteArray();
        byte[] body = in.readNBytes(len);
        raw.write(body);
        return raw.toByteArray();
    }

    private static int senderOf(byte[] frameWithPrefix) {
        try {
            int off = 0;
            while ((frameWithPrefix[off] & 0x80) != 0) off++;
            off++;
            byte[] body = java.util.Arrays.copyOfRange(frameWithPrefix, off, frameWithPrefix.length);
            Message req = RaftNettyServerRequestProto.parseFrom(body);
            for (Map.Entry<FieldDescriptor, Object> e : req.getAllFields().entrySet()) {
                if (e.getValue() instanceof Message inner) {
                    ByteString id = requestorId(inner);
                    if (id != null) return decode(id);
                }
            }
        } catch (IOException | RuntimeException e) {
            // unknown frame: treat as unidentified
        }
        return -1;
    }

    private static ByteString requestorId(Message m) {
        if (m.getDescriptorForType().getName().equals("RaftRpcRequestProto")) {
            FieldDescriptor f = m.getDescriptorForType().findFieldByName("requestorId");
            return (ByteString) m.getField(f);
        }
        for (Map.Entry<FieldDescriptor, Object> e : m.getAllFields().entrySet()) {
            if (e.getValue() instanceof Message inner && inner.getDescriptorForType().getName().equals("RaftRpcRequestProto")) {
                return requestorId(inner);
            }
        }
        return null;
    }

    private static int decode(ByteString id) {
        if (id.size() == 16) {
            java.nio.ByteBuffer b = id.asReadOnlyByteBuffer();
            long msb = b.getLong();
            long lsb = b.getLong();
            if (msb == ClusterNode.clientUuid(0).getMostSignificantBits()) return (int) (lsb / 2);
            return -1;
        }
        String s = id.toString(StandardCharsets.UTF_8);
        if (s.startsWith("n")) {
            try {
                return Integer.parseInt(s.substring(1));
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return -1;
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
            // closing
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            listener.close();
        } catch (IOException ignored) {
            // closing
        }
        for (Socket s : sockets) closeQuietly(s);
    }
}
