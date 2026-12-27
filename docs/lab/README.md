# Reliability lab

The lab runs a synthetic workload through a **sandbox** Kafka cluster into a consumer, injects a fault, and judges the consumer from the effects it recorded in PostgreSQL, not from its logs. Design: [ADR-0020](../adr/0020-reliability-lab.md). Code: `lab/` (library and the `streamcore-lab` CLI) and `lab-sample/` (the consumer under test).

> **Only point the lab at a sandbox cluster.** It creates and deletes topics (`lab-<runId>-orders`, `lab-<runId>-orders-dlq`) and creates and drops a table (`lab_effects_<runId>`). The library does not check that the cluster is a sandbox; the caller does (ADR-0019). The control plane refuses non-sandbox clusters. The CLI trusts you.

## The system under test: the order processor

`lab-sample` holds a small consumer that reads orders, validates them, calls a pricing service over HTTP, writes one effect row per order and commits offsets after the work is done. Correct behaviour with no bugs:

- poll thread plus one worker thread; the poll thread keeps polling, pauses the partitions when its bounded queue (4 batches of up to 100 records) is full, and commits (synchronously, per finished batch) only what the worker has finished; per-partition order is preserved;
- invalid payload: sent to the DLQ with `streamcore-dlq-reason` and `streamcore-dlq-source` headers, processing continues;
- pricing call: 2 s timeout, up to 5 attempts with exponential backoff (100, 200, 400, 800 ms), then the record goes to the DLQ;
- effect insert: `insert ... on conflict (experiment_id, event_key, seq) do nothing`.

It runs in-process with `start()`, `pause()`, `resume()`, `setProcessingDelay(Duration)`, `crash()` and `stop()`.

### Seeded bugs

Each bug is a flag (`--bug <id>`). The ids are the `SampleBugId` values of the API.

| Bug | What it does wrong |
|---|---|
| `commit_before_process` | commits the polled offsets before processing; a crash loses the batch |
| `not_idempotent` | plain insert; the effects table of that run has no unique key; a redelivery writes a second effect |
| `parallel_breaks_order` | processes the records of a batch on 8 threads, so records of one key overtake each other |
| `crash_on_invalid` | throws on an invalid payload and the consumer stops |
| `no_dependency_timeout` | calls pricing with no timeout and no retry; a failed call drops the record |
| `unbounded_buffer` | unbounded queue, never pauses the partitions |
| `slow_poll_loop` | calls pricing inside the poll loop (no worker thread); a batch that takes longer than `max.poll.interval.ms` gets the consumer thrown out of the group and the same batch is polled again |

### How faithful is `crash()`?

It is a **thread-level kill, not a process kill**. Threads are interrupted, nothing is committed, buffered records and the half-done batch are dropped, JDBC connections and the HTTP client are torn down. One difference: the Kafka consumer is closed with a zero timeout, which still sends a LeaveGroup request, so the group rebalances at once. A killed process would be noticed only after `session.timeout.ms` (6 s here). An unclosed `KafkaConsumer` cannot be used instead: its heartbeat thread keeps the member alive until `max.poll.interval.ms`. A real `SIGKILL` of a host is covered by the engine's own crash tests, not by the lab.

## The experiments

Defaults are small (a run takes about 5 to 30 s) so the whole catalogue runs in CI. Raise them with `--set key=value` within the limits (`streamcore-lab list` prints defaults). Every run first sends a baseline (60 events at 100/s, no fault) and reports its throughput and latency, then runs the fault phase. Invariants are judged on the fault phase.

| Experiment | Fault | Invariants | Catches |
|---|---|---|---|
| `duplicate` | 30 % of the records are produced twice (same key, seq, checksum) | `no_duplicates`, `no_loss` | `not_idempotent` |
| `delay` | 25 % of the records are produced 1.5 s late with their original (older) timestamp, so later seq numbers reach the log before earlier ones | `per_key_order`, `no_loss`, `bounded_latency` | `parallel_breaks_order` |
| `reorder` | 50 % of the keys are written to two partitions (even seq to one, odd to the other) and the earlier seq is produced 100 ms after the later one | `per_key_order`, `no_loss` | `parallel_breaks_order` |
| `invalid_schema` | 20 % invalid records: malformed JSON, missing field, wrong type, bad checksum | `invalid_to_dlq`, `no_loss` | `crash_on_invalid` |
| `slow_consumer` | 120 records waiting, every record takes 80 ms; `max.poll.interval.ms` 5 s | `lag_recovers`, `no_loss` | `slow_poll_loop` |
| `consumer_crash` | consumer killed mid-batch (60+ events done, some processed but uncommitted, some buffered), a new instance starts in the same group | `no_loss`, `no_duplicates` | `commit_before_process` (loss), `not_idempotent` (duplicates) |
| `dependency_failure` | Toxiproxy between consumer and pricing: 800 ms latency for 1/3 of a 5 s outage, then a `timeout` toxic (connection held, cut after 3 s) | `no_loss`, `progress_after_outage` | `no_dependency_timeout` |
| `burst` | 4 events/s for 2 s, then 10x (40/s) for 3 s, then 4/s for 1 s; every record takes 80 ms; `max.poll.interval.ms` 3 s | `bounded_latency`, `lag_recovers`, `no_loss` | `slow_poll_loop` |
| `saturation` | 3,000 events at 1,500/s into a consumer that needs 5 ms per record | `bounded_memory` | `unbounded_buffer` |

`delay` and `reorder` catch the same bug, `burst` and `slow_consumer` the same bug, `duplicate` and `consumer_crash` share one: there are 9 experiments and 7 bugs.

### What each invariant claims, and its threshold

All are computed from the effects table (and the DLQ topic), never from the consumer's logs. Every threshold is a setting and appears in the evidence.

- `no_loss`: every valid event produced in the fault phase has at least one effect row with the right checksum. No tolerance.
- `no_duplicates`: no (key, seq) has more than one row. No tolerance.
- `per_key_order`: for each (key, partition), effect rows in the order they were written have strictly increasing Kafka offsets. This is the order Kafka guarantees. **It does not claim order across partitions**: for the keys the `reorder` experiment writes to two partitions, the evidence reports `seqInversionsAnyPartition` (how often a higher seq was applied before a lower one) as a measurement of how strong the fault was, but only per-partition order is judged.
- `invalid_to_dlq`: every invalid record is in the DLQ topic and none of them has an effect row.
- `bounded_latency`: all events processed, and the 99th percentile of (effect time minus produce time) is at most `latencyThresholdMs` (default 30 s, deliberately generous). Events never processed fail it.
- `lag_recovers`: the consumer group's lag (end offsets minus committed offsets, from the broker) reached zero within `recoverySeconds` (default 40) after production ended. The measured time is in the evidence.
- `bounded_memory`: the largest number of records the consumer held in memory (queued or in flight, sampled every 20 ms) is at most `maxBufferedRecords` (default 1,000; the sample consumer's own bound is under 700). The change in JVM heap is reported as a measurement but not judged, because heap numbers are noisy.
- `progress_after_outage`: an effect is written within `progressSeconds` (default 15) after the dependency is restored.

Timing-based invariants can be flaky on a slow machine; the defaults leave a wide margin and the report always shows the measured value.

### What was not made detectable

The ADR lists the bugs and experiments, not the pairing. The pairing above is this implementation's choice. `dependency_failure` catches `no_dependency_timeout` through `no_loss` (a record dropped while a call fails); it does not show an indefinitely stuck consumer, because a Toxiproxy `timeout` toxic is cut after 3 s.

## Limits and cleanup

- Maximum duration of a run: default 120 s, maximum 900 s (`maxDurationSeconds`). Maximum events: 1,000,000. Maximum rate: 10,000/s. Settings above their limit are rejected before anything is created. When the duration limit stops a run, the report says `limitHit: "max_duration"`. The limits at their maximum were not exercised.
- Settings that would leave nothing to judge are rejected too: `maxDurationSeconds` and `baselineEvents` must be at least 1, and `invalidRatio` of `invalid_schema` must be above 0.
- An invariant with zero events to judge (no expected events, no effects, no invalid records sent, no memory samples) fails with the evidence `reason: "nothing to judge"`; it never passes vacuously.
- A run stopped by a limit before its plan finished cannot pass: invariants that held are reported as failed with `inconclusive: true` and the limit in the evidence `reason`. The report status stays `passed` or `failed` (the API contract has no third state).
- An event counts as sent only once Kafka acknowledges it. If any send fails, the run fails with `Producer failed: ...` rather than reporting the unsent events as consumer loss.
- Cleanup (consumer, proxy, table, topics) runs in a `finally`, so it also happens when the run dies with an `Error`.
- Cleanup runs in `finally`, also after a failure or cancellation, and the report says `cleanup: done | partial | failed`.
- A crashed runner leaves names a command can find. Run ids are UUIDv7, so the creation time is in the name:

```bash
streamcore-lab cleanup --bootstrap localhost:9094 --jdbc-url jdbc:postgresql://localhost:55432/lab \
  --jdbc-user lab --jdbc-password-env LAB_DB_PASSWORD --older-than 1h [--dry-run] [--toxiproxy http://127.0.0.1:8474]
```

It removes `lab-<uuid>-orders[-dlq]` topics, `lab_effects_*` tables and `lab-<uuid>` Toxiproxy proxies older than the given age. A leftover whose age cannot be determined (a table not made by this lab version, a run id that is not a UUIDv7) is removed only with `--older-than 0`.

This command sweeps by age across every run, so choose an age longer than any run that may still be going. The control plane does not use the sweep: after a restart it removes only the resources carrying the interrupted run's id (`LabCleanup.cleanupRun`). A control-plane run whose instance no longer owns it (closed elsewhere) is cancelled within one heartbeat (10 s) and cleans up after itself; see "Ownership and heartbeat" in [the control plane docs](../control-plane/README.md).

## Running the CLI against the Compose stack

The effects table needs a PostgreSQL the lab can reach from the host. The Compose database is not published, and its roles are for the control plane, so use a throwaway one:

```bash
docker run -d --name lab-db -p 127.0.0.1:55432:5432 -e POSTGRES_PASSWORD=lab -e POSTGRES_USER=lab -e POSTGRES_DB=lab postgres:17-alpine
docker compose up -d kafka                           # Kafka is on localhost:9094 for tools on the host
docker compose --profile lab up -d toxiproxy         # API on 127.0.0.1:8474, proxy port 8666
./gradlew :lab:installDist                           # lab/build/install/streamcore-lab/bin/streamcore-lab
export LAB_DB_PASSWORD=lab

lab/build/install/streamcore-lab/bin/streamcore-lab list
lab/build/install/streamcore-lab/bin/streamcore-lab run duplicate --bug not_idempotent \
  --bootstrap localhost:9094 --jdbc-url jdbc:postgresql://localhost:55432/lab --jdbc-user lab \
  --jdbc-password-env LAB_DB_PASSWORD --out report.json
lab/build/install/streamcore-lab/bin/streamcore-lab run dependency_failure \
  --bootstrap localhost:9094 --jdbc-url jdbc:postgresql://localhost:55432/lab --jdbc-user lab \
  --jdbc-password-env LAB_DB_PASSWORD --toxiproxy http://127.0.0.1:8474
```

Exit codes: 0 all invariants passed, 1 an invariant failed, 2 the run could not be completed (or a usage error). The password is never read from the command line: `--jdbc-password` is rejected, only `--jdbc-password-env VAR` exists. Other options: `--set key=value` (repeatable), `--bug id` (repeatable), `--kafka-properties file` (security settings for the Kafka clients), `--toxiproxy-listen-port`, `--toxiproxy-client-host`, `--toxiproxy-client-port`, `--toxiproxy-upstream-host`.

### Toxiproxy wiring

`dependency_failure` needs a Toxiproxy; without `--toxiproxy` the experiment is unavailable and the CLI exits 2 with a clear message before creating anything. The lab starts its pricing service on the host (bound to `0.0.0.0`, for the duration of the run, because the proxy runs in a container), creates a proxy named `lab-<runId>` that listens on port 8666 inside the Toxiproxy container and forwards to `host.docker.internal:<pricing port>`, and points the consumer at `127.0.0.1:8666`. The Compose service publishes 8666 on loopback and maps `host.docker.internal` to the host gateway. One lab run at a time per Toxiproxy (the proxy port is fixed); a second run fails at proxy creation. The Toxiproxy image is pinned by tag and digest in `docker-compose.yml`.

## Running from the console

The control plane runs the same library for the console (`docs/control-plane/README.md`, "Reliability lab"): `POST /api/v1/workspaces/{ws}/lab/runs` with `{experiment, clusterId, config?, sampleBugs?}`, then `GET .../lab/runs/{runId}` until the status is no longer `running`, or `POST .../cancel`. Only a cluster marked as a sandbox is accepted; the effects tables go to the `lab_effects` schema of the control plane's database (or the database in `streamcore.lab.effects-jdbc-*`). One run per workspace, one at a time in the process by default. A run that was running when the control plane stopped is closed as `error` ("control plane restarted") and its leftovers are cleaned up at the next start. Several control-plane instances may share the database: each run records its owner and a heartbeat, startup recovery only closes runs whose heartbeat is stale, a run that outlives its `maxDurationSeconds` plus 2 minutes no longer blocks new runs, and cancelling a run another live instance owns is carried out by that instance within about 10 s (details in the control-plane README).

With Docker Compose the lab runs inside the `app` container, so the pricing-service reachability issue of the CLI section is solved by name: the `app` service sets `STREAMCORE_LAB_TOXIPROXY_URL=http://toxiproxy:8474`, `..._TOXIPROXY_CLIENT_HOST=toxiproxy` (the consumer reaches the proxy through Toxiproxy's own container name and port 8666) and `..._TOXIPROXY_UPSTREAM_HOST=app` (Toxiproxy reaches the pricing service, bound to `0.0.0.0` for the run, at the `app` service name). Start the proxy with `docker compose --profile lab up -d toxiproxy`; without it `dependency_failure` answers 422 and the other eight experiments are unaffected.

## Report format

JSON, exactly the `LabReport` schema of `docs/api/openapi.yaml`: `environment` (OS, CPU model and cores, memory, JVM and flags, Kafka client and broker info, PostgreSQL and Toxiproxy versions, all read from the running system), `config` (resolved settings plus `experiment`, `runId`, `sampleBugs`), `baseline` and `fault` (measurements), `invariants` (each with `passed` and `evidence`: counts, thresholds, measured values, example keys), `limitHit` and `cleanup`. The CLI also prints a readable summary. Status is `passed` when every invariant passed, else `failed`.

## Tests

`LabGateTest` is the Phase 5 gate: for each experiment it runs with the bug(s) it catches (the matching invariant must fail with evidence) and with no bugs (every invariant must pass). It needs Docker (Kafka, PostgreSQL and Toxiproxy via Testcontainers). The Toxiproxy image defaults to `ghcr.io/shopify/toxiproxy:2.12.0`; set `LAB_TOXIPROXY_IMAGE` to use another tag or a locally built image. `LAB_GATE_ONLY=<experiment>` restricts it to one experiment while debugging.
