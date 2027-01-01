# ADR-0038: Resetting consumer group offsets, by request and approval

Status: Accepted

## Context

ADR-0028 narrowed model proposals to replays, because StreamCore had no offset reset to map a proposal onto. Operators still reset offsets by hand with `kafka-consumer-groups.sh` when a consumer is stuck on a poison record or must skip a backlog, which bypasses StreamCore's roles, approval and audit. A reset is a write into a consumer group: done while members run it is rejected or undone, and a wrong target loses or repeats records.

## Decision

- **An offset reset is a request with the replay flow's checks:** whoever may plan a replay creates it, it waits for approval, and whoever may approve a replay approves it. On a cluster that is not a sandbox (ADR-0019), with the workspace's second-approver setting on (ADR-0026), the creator cannot approve their own request. Pending requests expire after the same time as replays. Every step is audited (`offset_reset.requested`, `.approved`, `.rejected`, `.applied`, `.failed`, `.expired`).
- **Scope:** one consumer group, one topic, all or chosen partitions. Targets: `earliest`, `latest`, a timestamp (the first offset at or after it, from the time index), a specific offset per partition, or a shift by N (negative or positive), each clamped to the partition's start and end offsets.
- **A plan is computed when the request is made and shown before approval:** per partition the current committed offset, the new offset, and how many records would be skipped or read again. Approval recomputes it and refuses when the group's committed offsets moved since the plan (someone else reset or the group consumed), so the approver approves what they saw.
- **Only for an empty group.** The reset is applied with the Kafka admin client (`alterConsumerGroupOffsets`) only when the group has no active members; otherwise it fails with a clear reason and nothing changes. StreamCore never removes members from a group.
- **Model proposals:** the diagnosis model may propose `kind: "offset-reset"` (for example past a poison record on a stuck consumer), validated against the snapshot like a replay proposal: the group and topic must exist in the snapshot, and the target must be one of the allowed kinds. It becomes a normal request marked as model-proposed, with the same settings switch as replay proposals, and never runs without a person approving it.
- **Kafka permissions** the cluster credentials need: Describe and Read on the group, Describe and Read on the topic (an offset commit needs Read on both); StreamCore documents this and reports a missing permission as a failed request, not a crash.

## Consequences

- Resets go through the same roles, approvals and audit as replays, and the console shows what would be skipped or repeated before anyone approves.
- A running consumer must be stopped before its group can be reset; StreamCore does not do that for the operator.
- The evaluation's proposal metric covers offset-reset proposals too; the model's scores stay unmeasured until M11.1 runs.
