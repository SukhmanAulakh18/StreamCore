# ADR-0020: The reliability lab runs experiments against a sandbox and checks invariants from recorded effects

## Status
Accepted (2026-12-19). Implemented in Phase 5.

## Context
The Lab must show what delivery guarantees mean in practice: what a consumer does under duplicates, delays, reordering, invalid data, slow processing, crashes, failing dependencies, bursts and saturation. The Phase 5 gate is strict: every experiment must catch a deliberately seeded bug in a sample consumer and must pass when the bug is off.

## Options considered
1. Chaos tooling against the user's real services
2. A library and CLI that drive a synthetic workload through a sandbox Kafka into a system under test, and judge the system by its recorded effects
3. Only simulations, with no real broker

## Decision
Option 2.
- **Module `lab/`**: a Java library and CLI (`streamcore-lab`). The control plane uses the same library to run experiments from the console. Experiments only ever target sandbox clusters (ADR-0019).
- **System under test (SUT).** `lab-sample/` holds a reference consumer, "order processor", that reads `orders`, calls a dependency (a small HTTP pricing service), writes its effect to a PostgreSQL table and commits offsets. Each seeded bug is a flag: process-then-commit swapped to commit-then-process, no idempotency on redelivery, parallel processing that breaks per-key order, crash on an invalid payload instead of sending it to a DLQ, no timeout or retry with backoff on the dependency, an unbounded in-memory buffer, and a poll loop that exceeds `max.poll.interval.ms`. The SUT runs in-process under the runner's control so it can be paused, slowed or killed.
- **Experiments**, each with a configuration, a baseline run, faults, limits, logs, measurements, a report and cleanup:
  - duplicate (redeliver records), delay, reorder across partitions, invalid schema, slow consumer, consumer crash (kill and restart mid-batch), dependency failure (latency and cuts through Toxiproxy between the SUT and its dependency), burst, and saturation.
- **Synthetic events** carry an experiment id, a per-key sequence number and a checksum, so effects can be matched to inputs exactly.
- **Invariants** are checked from recorded effects, not from the SUT's logs: no loss (every input has an effect), no duplicate effects, per-key order, invalid records end up in the DLQ, bounded end-to-end latency and lag recovery time under burst, bounded memory under saturation, and progress after a dependency outage. Each experiment declares which invariants apply.
- **Limits.** Every run has a maximum duration (default 2 minutes, max 15), maximum events (max 1,000,000) and maximum rate; the runner stops at the first limit and reports it.
- **Cleanup.** Each run uses topics and tables named with its run id and deletes them at the end, also after a failure. A crashed runner leaves names a cleanup command can find.
- **Reports** are JSON plus a rendered view: configuration, environment (the same fields as benchmarks), baseline and fault measurements, each invariant with pass or fail and the evidence (counts, example keys and offsets).

## Reasons
- Judging by recorded effects is what the user cares about, and it cannot be fooled by a consumer that logs success without doing the work.
- Running the SUT in-process makes crashes and pauses precise and repeatable in tests.
- Toxiproxy injects network faults without kernel privileges and works in Docker Compose and CI.

## Trade-offs
- The SUT is our own sample; testing a user's real service needs an adapter for its effects, which is later work.
- In-process crashes simulate a killed consumer, not a killed host; the engine's own crash tests cover real `SIGKILL`.
- Timing-based invariants (latency, recovery) need tolerances and can be flaky on slow CI machines; they use generous bounds and report measured values.

## Validation
The gate: for each experiment, an automated test runs it twice, with the relevant seeded bug on (the report must fail the matching invariant) and off (every invariant must pass).

## Revisit when
Users want to run experiments against their own consumers, or in a staging environment.
