# Diagnostics

StreamCore takes a bounded snapshot of a cluster's metadata and runs deterministic rules over it (ADR-0023). No model is
involved yet: every report says `"model": {"used": false, "reason": "no model configured"}`. The optional model arrives
in milestone 8.2.

## The snapshot

The collector takes two samples `streamcore.diagnostics.window` apart (default 15 s, at most 30 s) through the read-only
Kafka gateway (ADR-0014). Rates and trends are the difference between them.

It contains:

- broker count and controller id;
- per topic: name, DLQ flag (the admin's mark or the name convention, ADR-0019), and per partition the leader, replicas,
  ISR, start offset and the end offset in both samples;
- per consumer group: id, state in both samples, member count, and per partition with a committed offset the committed and
  end offsets in both samples and the owning member id;
- the limits in force and whether they cut anything off.

It does **not** contain record values, keys, headers, topic or broker configs, client hosts or credentials. Topic, group
and member names are the only free text. Treat them as untrusted.

Internal topics (names starting with `__`) are left out. At most `max-topics` (500) topics and `max-groups` (200) groups
are read, taking the first names in sorted order; `limits.topicsCapped` and `limits.groupsCapped` say that the snapshot
is incomplete. An end offset of `-1` (topics) or `null` (groups) means it could not be read, for example because the
partition has no leader.

## Rules

Rules judge the second sample and use the first only to see what changed. Property names are under
`streamcore.diagnostics.thresholds`.

| Rule | Severity | Condition | Default thresholds |
|---|---|---|---|
| `offline-partitions` | critical | A partition has no leader. | none |
| `under-replicated-partitions` | warning | ISR is smaller than the replica list (offline partitions excluded). | none |
| `partition-skew` | warning | A topic with 2 or more partitions, retaining at least `skew-min-messages`, has a partition whose growth in the window is `skew-ratio` times the mean growth or more. If the topic grew by fewer than `skew-min-growth` messages, end offsets are compared instead. | `skew-min-messages` 1000, `skew-ratio` 3.0, `skew-min-growth` 100 |
| `consumer-lag-growing` | warning | A group's total lag rose, by at least `lag-growth-min`, to at least `lag-min`. | `lag-growth-min` 100, `lag-min` 1000 |
| `stuck-consumer` | critical | A group with members has a partition with lag whose committed offset did not move while the end offset grew, and the group committed on no other partition. | none |
| `stuck-consumer` | warning | The same on some partitions, while the group still committed on others (stalled or slow, not stopped). | none |
| `lag-without-members` | warning | A group with no members has lag. | total lag above 0 |
| `rebalancing` | warning | The group is rebalancing in both samples (`PREPARING_REBALANCE`, `COMPLETING_REBALANCE`, or `ASSIGNING` / `RECONCILING` of the new consumer protocol). | none |
| `unassigned-partitions` | warning | A stable group with members has committed offsets on a partition no member owns. | none |
| `dlq-inflow` | warning | A dead letter queue's end offsets grew during the window. | growth above 0 |
| `dlq-inflow` | info | It did not grow but holds messages. | size above 0 |

Each finding has an explanation, evidence (exact topic, partition, group, value and threshold) and read-only next
checks. Findings are ordered by severity, rule id and reference, so the same snapshot always gives the same report.

Things to keep in mind:

- A consumer that commits less often than the window can look stuck. The default Kafka auto-commit interval is 5 s,
  which is why the default window is 15 s: a healthy auto-committing consumer commits at least twice in it.
- Skew is judged by growth in the window only when the topic grew by at least `skew-min-growth` messages (default 100);
  with less traffic, end offsets are compared instead, so a few new messages cannot raise a warning.
- A ratio of 3.0 cannot be reached by a topic with only 2 partitions (the largest possible max/mean is 2).
- Old offsets for a topic that running consumers no longer subscribe to look like unassigned partitions.

## No rule matched

An empty finding list means that none of the conditions above held in this window. It does not mean the cluster or the
application is healthy: causes such as application bugs, broker disks or client configuration are outside the rules, and
slow trends may not show in a few seconds. A capped snapshot also says nothing about what it left out.

## API

| Request | Role | Result |
|---|---|---|
| `POST /api/v1/workspaces/{ws}/clusters/{clusterId}/diagnostics` | operator | `202` with a summary and `Location`; collection runs in the background. |
| `GET .../diagnostics` | viewer | Summaries, newest first, with counts by severity (`limit`, `cursor`). |
| `GET .../diagnostics/{reportId}` | viewer | The report with its snapshot and findings. |

A report is `RUNNING`, then `DONE` or `FAILED`. A failed report carries only a fixed error text (authentication failed,
timed out, could not connect, or unexpected failure), never the client's own message.

## Limits

- One running report per cluster and two per workspace; a further `POST` gets `409`. A control-plane process also
  collects at most 8 at once.
- A report still running 10 minutes after it started is treated as abandoned (for example after a restart): the next
  `POST` in that workspace marks it `FAILED` and it stops counting.
- Reports are stored in `diagnostic_reports` under row-level security and are deleted with their cluster. There is no
  other retention limit yet.
- Starting and finishing a report are audit events (`diagnostics.started`, `diagnostics.finished`); they hold no snapshot
  content.
