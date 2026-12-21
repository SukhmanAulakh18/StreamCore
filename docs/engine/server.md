# Engine server and client

A TCP server for [wire protocol v1](protocol.md) and a blocking Java client. Decision record: [ADR-0013](../adr/0013-blocking-io-on-virtual-threads.md).

> **Security.** The protocol has no authentication and no TLS. The server binds to loopback (`127.0.0.1`) by default. Never expose it to an untrusted network.

The engine is experimental. It is not production-ready and not Kafka-compatible.

## Running

```bash
./gradlew :engine:runServer
./gradlew :engine:runServer -PserverArgs="--data-dir /tmp/sc --port 7171"
```

Arguments: `--data-dir <path>` (required; defaults to `build/streamcore-data` for the Gradle task), `--port <n>` (default 7171; 0 picks a free port), `--host <h>` (default 127.0.0.1). Optional hardening flags: `--retention-bytes <n>` and `--retention-ms <n>` (log retention, off by default), `--max-total-partitions <n>` (default 4096), `--frame-timeout-ms <n>` and `--write-timeout-ms <n>` (default 30000 each). Bad arguments print a usage message and exit with code 2. On startup it prints `StreamCore engine (experimental) listening on host:port`. SIGTERM or Ctrl+C runs a shutdown hook that stops the server and then closes the broker.

Cluster mode (experimental, milestone 7.3: replication data path): add `--node-id <n> --peers 0=host:raftPort:dataPort,...`. See [replication.md](replication.md). Without these flags the server runs as a single node, as described here.

## Configuration (`ServerConfig`)

| Setting | Default | When it is hit |
|---|---|---|
| `host` | `127.0.0.1` | Loopback only by default. |
| `port` | 7171 | Bind fails with an `IOException` if taken. |
| `maxConnections` | 256 | Extra connections are closed immediately without a response; counted by `rejectedConnections()`. |
| `maxFrameBytes` | 2 MiB | A larger size prefix gets `FRAME_TOO_LARGE` (correlation id -1), then the connection closes. Must exceed `maxFetchBytes`. |
| `idleTimeout` | 60 s | A connection with no request for this long is closed. |
| `requestTimeout` | 30 s | A produce (single-record or batch) that is not durable in time gets `OVERLOADED` (retriable). The request stays queued and may still be written. |
| `frameTimeout` | 30 s | Once the first byte of a request frame arrives, the whole frame must arrive within this total time, or the connection is closed. Stops clients that trickle one byte at a time (the idle timeout alone resets on every byte). |
| `writeTimeout` | 30 s | A response write that has not finished within this time closes the connection. Sockets are blocking, so a watchdog thread checks the start time of each in-flight write every `writeTimeout / 4` (10 ms to 1 s) and closes the socket; the blocked write then fails. Stops clients that stop reading. |
| `maxFetchBytes` | 1 MiB | The `maxBytes` of every fetch is clamped to it. |

If `accept` fails (for example out of file descriptors) the acceptor logs, sleeps 100 ms and retries instead of spinning. `BrokerConfig.maxTotalPartitions` (default 4096) caps partitions across all topics; `CREATE_TOPIC` over it returns `INVALID_PARTITION` with a message naming the limit.

Memory per connection is bounded by `maxFrameBytes`, so the request buffers are bounded by `maxFrameBytes` times `maxConnections`.

## Error handling

- Requests on one connection are handled one at a time, in order.
- Unknown api, unsupported version, or a malformed body with a readable header: an error response with the request's correlation id; the connection stays open.
- An invalid or oversized size prefix leaves the stream out of sync: an error response with correlation id -1, then the connection closes.
- Broker exceptions map to error codes (see `ErrorMapper`); a failed commit validation maps to `INVALID_OFFSET`.
- Unexpected exceptions return `UNKNOWN_SERVER_ERROR` with the fixed message `internal error`. The cause and stack trace are logged on the server only.
- A socket write failure closes the connection quietly.

## Graceful shutdown

`StreamCoreServer.shutdown(Duration)` (also `close()`, with 10 s):

1. Stop accepting: the listening socket is closed.
2. Each connection finishes the request it is handling and sends its response. Idle connections are woken by closing their input side. The next request on a connection gets `SHUTTING_DOWN`, then the connection closes.
3. Wait until all connections end or the deadline passes, then force-close the rest.
4. The server does not close the `Broker`. The owner closes it afterwards, which drains the write queues. Acknowledged records are therefore durable per the flush policy.

## Client

```java
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreClient;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

try (StreamCoreClient c = StreamCoreClient.connect("127.0.0.1", 7171, Duration.ofSeconds(5))) {
    c.createTopic("orders", 3);
    var r = c.produce("orders", -1, "user-1".getBytes(StandardCharsets.UTF_8),
            "created".getBytes(StandardCharsets.UTF_8));
    var f = c.fetch("orders", r.partition(), r.baseOffset(), 1 << 16);
    c.commitOffset("my-group", "orders", r.partition(), r.baseOffset() + f.records().size());
} catch (StreamCoreException e) {
    System.err.println(e.code() + " retriable=" + e.retriable());   // the server answered with an error
}                                                                    // IOException: transport problem
```

One request is in flight per client; methods are synchronized. A correlation id mismatch closes the client and throws `IOException("protocol desync")`.
