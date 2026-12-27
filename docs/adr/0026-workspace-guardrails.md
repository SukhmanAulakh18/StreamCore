# ADR-0026: Workspace guardrails: a second approver and payload visibility

## Status
Accepted.

## Context
Two gaps remain around people inside a workspace. One admin can plan a production replay and approve it alone (the typed confirmation of ADR-0019 protects against mistakes, not against a single person). And every member, down to a viewer or a viewer API key, reads record keys, values and header values (threat T-9, review gap G-4).

## Options considered
1. Make both mandatory. Rejected: a one-person installation could no longer approve a production replay, and existing viewers would lose access on upgrade.
2. Two per-workspace settings, both off by default, changed only by an owner (chosen).
3. Per-topic or per-field visibility rules. More precise and much larger; not needed to close the gap.

## Decision

Settings live on `workspaces` (V11), are read with `GET /api/v1/workspaces/{ws}/settings` and changed with `PATCH` on the same path by an owner in a signed-in session (an API key or access token gets 403). A change is audited as `workspace.settings_changed` with the old and new values.

### `requireSecondApprover` (default false)
- When on, the person who planned a production replay cannot approve it: 403, "a second admin must approve this replay". "Production" is the existing rule (ADR-0019). A sandbox replay is unaffected, and the planner may still reject or cancel.
- "Person" is the attributed user: a replay planned with an API key or an access token belongs to the key's creator or the token's owner, which `replay_jobs.requested_by` already records. The approval audit entry names the requester and the approver.
- It may be turned on with fewer than two admins or owners. The settings response then carries a warning and the console shows it: production replays planned by the only admin cannot be approved until a second admin joins (those planned by an operator still can).

### `payloadMinRole` (`viewer`, `operator`, `admin`, `owner`; default `viewer`)
Below this role a response keeps its shape but hides content: each key, value and header value has `text: null` and `redacted: true`, `dlq` is null, and the event has `redacted: true`. A null key or value stays null. Kept: partition, offset, timestamp, sizes and header names. Header names are chosen by producers and can themselves be revealing, but hiding them would make a record's structure unreadable and break replay planning; do not put data in header names. `encoding` is reported as `utf8` for hidden content, so it does not reveal whether a value parses as JSON.

`filter` matches content, so below the role a non-empty filter answers 403, both on event browsing and when planning a replay (the plan's record count would answer the same question). Offsets and limits still work. A stored replay's filter text is returned as null to such a caller.

### Every path that returns payload content or text derived from it

| Path | Handling |
|---|---|
| `GET .../topics/{topic}/events` (event browser and DLQ browsing, which uses it, including decoded `dlq` error fields) | hidden below the role; `filter` 403 |
| `GET .../replays`, `GET .../replays/{id}` (`plan.samples`, `source.filter`) | hidden below the role |
| `POST .../replays` and its idempotent repeat, `.../approve`, `.../reject`, `.../cancel` (same job body) | hidden below the role; creating with a filter is 403 |
| `GET .../dlqs` | topic summaries only, no content |
| `GET .../stream` (SSE) | group lag and topic offsets only, no content |
| Diagnostics reports and their evidence | built from a metadata snapshot (ADR-0023); no content. What is sent to the model is unchanged |
| Lab run reports | evidence can name record keys, but only synthetic ones that the lab generated in its own sandbox topics (ADR-0020); no user data, so not hidden |
| Replay `error`, audit events, logs, traces | never carry payloads |

There is no CSV or NDJSON export. A test lists the handlers whose response type contains an event and fails when a new one appears.

## Consequences
- With the defaults nothing changes, apart from the new `redacted: false` on events.
- This limits what StreamCore shows. It does not limit Kafka access: anyone with their own credentials, or an admin who can register clusters elsewhere or replay into a topic read by other tools, is outside it.
- The second approver does not stop two colluding admins, one person holding two accounts, an admin marking the target cluster as a sandbox before planning (audited as `cluster.sandbox_changed`), or an owner turning the setting off (audited).
