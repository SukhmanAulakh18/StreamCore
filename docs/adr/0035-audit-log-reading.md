# ADR-0035: Reading the audit log: action prefixes and names resolved at read time

Status: Accepted

## Context

Targets in the audit log are ids, so a reader could not tell which cluster, replay or member a row was about. The action filter matched one exact name, so `replay` found nothing although there are many `replay.*` actions. The log is hash-chained (ADR-0018): what is stored cannot be changed afterwards, and a name copied into a row would go stale.

## Decision

- **Names are resolved when the log is read**, not stored. Each event in the response has a `targetLabel`: the object's current name, `deleted` or `no longer a member` when it is gone, and null when the target is already readable (a topic, a slug, a tool name). Every lookup is bound to the workspace whose log is read. Members are named only while they are members of it.
- **The action filter matches an action and everything below it.** `replay` finds `replay.*` but not `replays.x`. It is a range on `action` in the `C` collation, served by an index (migration V22), so the input needs no escaping.
- **The user who joins is the actor** of their own `invite.accepted` and `member.joined` events from now on. Existing rows keep `system`: rewriting them would break the chain.

## Consequences

- A label can differ from what the object was called when the event happened. Events that record a name in `details` still show it there, and the stored target id never changes.
- `targetLabel` is not covered by the hash chain. Verification is unaffected.
- A new kind of target shows its id until a lookup is added for it.
