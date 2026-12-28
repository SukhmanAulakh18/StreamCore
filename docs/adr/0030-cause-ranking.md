# ADR-0030: Ranking causes among rule findings

## Status

Accepted (2026-12-28).

## Context

The rules (ADR-0023) return findings ordered by severity, rule id and reference, and the report's main cause is the
first one. When one fault shows up as several findings, the first is often a symptom: on the five mixed cases of case
set v2 the main cause is wrong in four ([evaluation](../diagnostics/evaluation.md#results)). Five cases are too few to
tune on, so the ranking has to come from how Kafka behaves, not from those cases.

## Decision

A finding can be **explained by** one other finding. There is a link only when both point at the same object and the
direction follows from Kafka's behaviour. There is no global order of categories: findings with no link keep the
severity order they had.

| Upstream finding | Explains | Only when | Why |
|---|---|---|---|
| `offline-partitions` | `under-replicated-partitions` of a topic | every replica missing from that topic's ISRs sits on a broker that holds a replica of an offline partition and leads no partition (a broker that leads one is up) | One lost broker leaves unreplicated partitions without a leader and replicated ones short of a follower. |
| `lag-without-members` | `consumer-lag-growing` of the group | same group | Nothing reads, so lag can only rise. |
| `rebalancing` | `consumer-lag-growing` and `stuck-consumer` of the group | same group | A group that is rebalancing may process and commit nothing. |
| `stuck-consumer` | `consumer-lag-growing` of the group | without the stalled partitions the group's lag would not meet the lag rule | A partition that is not committed adds everything produced to it to the lag. |
| `stuck-consumer` | a growing `dlq-inflow` | the queue is named after (`.dlq`, `-dlq`, `.DLT`, `-dlt`) a topic the group is stalled on | A consumer that fails on records sends some to the queue and retries others. |
| `partition-skew` | `consumer-lag-growing` of a group reading the topic | without the hot partitions the group's lag would not meet the lag rule | A hot partition is read by one member, so it can fall behind while the rest keeps up. |

The two "would not meet the lag rule" conditions rerun the lag rule, with the same thresholds, on the remaining
partitions. A slow consumer that also shows a stall on some partitions is therefore not turned into a stuck one: its
other partitions still fall behind.

If several findings could explain one, the first of this order wins: no members, rebalancing, stalled, skewed. Every
link goes from an earlier to a later step of `offline < under-replicated` and
`no members, rebalancing, skew < stuck < lag, dlq`, so there are no cycles.

**Order.** A finding and everything it explains form a tree. Trees are ordered by the most severe finding in them, then
by the old order of their root; the root comes first, then what it explains. So a warning that causes a critical
finding ranks as critical, and unrelated findings keep their order. The API returns `explainedBy` (rule id and title of
the explaining finding, or null); the console shows it as "Likely caused by". Each finding keeps its own runbook. The
ranking is deterministic code; no model is involved, and the model prompt is unchanged.

Links left out on purpose:

- `under-replicated-partitions` does not explain consumer findings. Consumers keep reading from the leader; it is
  producers with `acks=all` that fail below `min.insync.replicas`, which the snapshot does not show.
- `offline-partitions` does not explain lag or stalls. An offline partition's end offset cannot be read, so it is not
  in the lag, and it does not stop a consumer reading other partitions. It is critical and ranks high anyway.
- `dlq-inflow` explains nothing: it is a symptom or an independent fault.

## What it can get wrong

- **Reverse causation.** A thread stuck on a record can exceed `max.poll.interval.ms` and start a rebalance. The
  ranking would then blame the rebalance. Two samples of metadata cannot tell the two apart.
- **Coincidence.** Sharing a group or a broker does not prove cause. A queue can grow because of bad records on one
  partition while another is stalled for a different reason.
- **Missed links.** A queue not named after its topic (marked as a queue by an admin) is not linked, and neither is one
  written by a consumer that is not stalled.
- **Faults outside the rules** (a slow database, bad producer data) are still not named; the ranking only orders what
  the rules found.
- **Same severity, unrelated.** The order between unrelated warnings is still by rule id, which says nothing about
  which matters more.

## Evidence

The case set is small and synthetic, written by the same project as the rules. New mixed cases, all held out, were
written from the table above before the rules were changed, so they test that the code does what this record says more
than they test that the record is right about real clusters. Results are in the
[evaluation](../diagnostics/evaluation.md#cause-ranking).

## Alternatives

- A fixed category order (brokers, then consumers, then symptoms): simple, but it reorders unrelated problems, so a
  warning about one application could outrank a critical fault in another.
- Ranking by the optional model: not measured (M11.1), costs money and is off by default.
