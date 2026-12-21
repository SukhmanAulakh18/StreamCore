package io.github.sukhmanaulakh18.streamcore.loadgen;

import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreClient;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRecord;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** The per-connection operations of each workload. One instance is used by exactly one connection thread. */
final class Ops implements OpenLoopRunner.Op, AutoCloseable {
    private static final int FETCH_MAX_BYTES = 64 * 1024;

    private final Config cfg;
    private final int connection;
    private final byte[] value;
    private final long[] fetchOffset;
    private StreamCoreClient client;
    private long seq;
    private boolean productive = true;

    Ops(Config cfg, int connection) {
        this.cfg = cfg;
        this.connection = connection;
        this.value = new byte[cfg.recordBytes()];
        java.util.Arrays.fill(value, (byte) 'x');
        this.fetchOffset = new long[cfg.partitions()];
    }

    @Override
    public void run() throws Exception {
        long n = seq++;
        productive = true;
        int partition = (int) ((n + connection) % cfg.partitions());
        boolean produce = switch (cfg.workload()) {
            case PRODUCE -> true;
            case FETCH -> false;
            case MIXED -> (n & 1) == 0;
        };
        try {
            if (client == null) client = StreamCoreClient.connect(cfg.host(), cfg.port(), cfg.readTimeout());
            if (produce) {
                produceOnce(partition);
            } else {
                FetchResponse r = client.fetch(cfg.topic(), partition, fetchOffset[partition], FETCH_MAX_BYTES);
                // Tail the partition; at its end, start over so a fetch workload keeps returning data.
                productive = !r.records().isEmpty(); // an empty fetch is not a successful read
                fetchOffset[partition] = r.records().isEmpty() ? 0 : r.records().getLast().offset() + 1;
            }
        } catch (IOException e) {
            closeQuietly(); // reconnect on the next request; the reconnect time shows up in that request's latency
            throw e;
        }
    }

    @Override
    public boolean productive() {
        return productive;
    }

    private void produceOnce(int partition) throws IOException {
        long ts = System.currentTimeMillis();
        if (cfg.batch() == 1) {
            client.produceBatch(cfg.topic(), partition, List.of(new ProduceRecord(ts, key(), value)));
            return;
        }
        List<ProduceRecord> records = new ArrayList<>(cfg.batch());
        for (int i = 0; i < cfg.batch(); i++) records.add(new ProduceRecord(ts, key(), value));
        client.produceBatch(cfg.topic(), partition, records);
    }

    private byte[] key() {
        return new byte[] {(byte) connection, 0, 0, 0, 0, 0, 0, 0};
    }

    private void closeQuietly() {
        try {
            if (client != null) client.close();
        } catch (IOException ignored) {
            // already failing
        }
        client = null;
    }

    @Override
    public void close() {
        closeQuietly();
    }
}
