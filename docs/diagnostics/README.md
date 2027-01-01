# Diagnostics

StreamCore takes a bounded snapshot of a cluster's metadata and runs deterministic rules over it (ADR-0023). By default
no model is involved: a report says `"model": {"used": false, "reason": "no model configured", "status": "SKIPPED", ...}`
and no network call is made beyond the Kafka cluster. An [optional model](#optional-model) can be enabled.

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
| `consumer-lag-growing` | warning | A group's total lag rose, to at least `lag-min`, and either by at least `lag-growth-min` and `lag-growth-share-min` of the records produced to its partitions in the window, or (a consumer somewhat slower than a quiet topic) by at least `lag-slow-growth-min` and `lag-slow-growth-share-min` of them while the lag is at least `lag-backlog-seconds-min` seconds of that traffic. A consumer that commits large batches can still be missed in a window where it happens to commit twice. | `lag-growth-min` 100, `lag-min` 1000, `lag-growth-share-min` 0.05, `lag-slow-growth-min` 30, `lag-slow-growth-share-min` 0.2, `lag-backlog-seconds-min` 60 |
| `stuck-consumer` | critical | A group with members has a partition with lag whose committed offset did not move while the end offset grew, and the group committed on no other partition. | none |
| `stuck-consumer` | warning | The same on some partitions, while the group still committed on others (stalled or slow, not stopped). | none |
| `lag-without-members` | warning | A group with no members has lag. | total lag above 0 |
| `rebalancing` | warning | The group is rebalancing in both samples (`PREPARING_REBALANCE`, `COMPLETING_REBALANCE`, or `ASSIGNING` / `RECONCILING` of the new consumer protocol). | none |
| `unassigned-partitions` | warning | A stable group with members has committed offsets on a partition no member owns. | none |
| `dlq-inflow` | warning | A dead letter queue's end offsets grew during the window, or it received records in the 5 minutes before the second sample. | growth above 0, or recent records above 0 |
| `dlq-inflow` | info | It did not grow but holds messages. | size above 0 |

`stuck-consumer` leaves out a partition whose owning member is slow rather than stalled: on the partitions where that
member's commits moved, more records are still waiting (summed) than arrived there during the window. A consumer that
works through a backlog in large batches does not reach every partition between two samples. The cost: a partition that
really is stuck on a member that is also behind is not named by this rule; `consumer-lag-growing` still reports the group
if its lag rises enough.

Each finding has an explanation, evidence (exact topic, partition, group, value and threshold), read-only next
checks and `runbook`: the anchor of its rule's section in the [Kafka incident runbooks](../runbooks/kafka-incidents.md),
which the console links. It is fixed by the rule, and null in reports stored before the field existed.

### Cause ranking

The first finding of a report is its main cause. One fault often shows up as several findings, so a finding can name the
one that likely caused it (`explainedBy`, shown in the console as "Likely caused by"). There is a link only where both
findings share an object ([ADR-0030](../adr/0030-cause-ranking.md)):

- offline partitions explain under-replication of a topic whose missing replicas are all on a broker that holds an
  offline partition and leads nothing;
- a group with no members, or one that is rebalancing, explains its own lag (and a rebalance its stall);
- a stalled consumer explains its group's lag, when the lag rule would not fire without the stalled partitions, and a
  growing dead letter queue named after a topic it is stalled on;
- a skewed topic explains a group's lag, when the lag rule would not fire without the hot partitions.

A finding and what it explains are placed together, cause first, as high as the most severe of them. Unrelated findings
are ordered by severity, rule id and reference, which between two warnings says nothing about which matters more. The
same snapshot always gives the same report. A link is a likely explanation, not proof: a stuck thread can, for example,
cause the rebalance that the ranking then blames. The console still groups findings by severity, so a warning that
causes a critical finding is shown below it, and the "Likely caused by" line connects the two.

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
slow trends may not show in a few seconds. A capped snapshot also says nothing about what it left out. The
[evaluation set](evaluation.md) includes causes the rules miss, and records how the rules score.

## Optional model

A model can add hypotheses next to the rule findings. The findings stay the primary result.

### Enabling it

Set the API key in the environment and select the provider:

```sh
export ANTHROPIC_API_KEY=...   # the only place the key is read from
export STREAMCORE_DIAGNOSTICS_MODEL_PROVIDER=anthropic
```

If the provider is `anthropic` and `ANTHROPIC_API_KEY` is not set, startup fails with a message naming the variable. The
key is not a property, and is never logged, stored or put in a report. Settings are under
`streamcore.diagnostics.model`:

| Property | Default | Meaning |
|---|---|---|
| `provider` | `none` | `none` or `anthropic` (the Claude Messages API, through the official Java SDK). |
| `model` | `claude-opus-5-6` | Model id. |
| `effort` | `medium` | `low`, `medium`, `high`, `xhigh` or `max`. |
| `max-turns` | `8` | Most requests per report, 1 to 16. |
| `max-tokens` | `16000` | Output limit of each request. |
| `timeout` | `120s` | Time for one diagnosis, at most 3 minutes. Each request gets what is left; SDK retries of a request can extend it. |
| `prices` | see below | USD per million tokens, used for the cost estimate. |
| `daily-token-budget` | `0` | Tokens per workspace and UTC day; 0 is no limit. |
| `max-retries` | `2` | Retries by the SDK, 0 to 2. |
| `fallbacks` | `true` | Server-side refusal fallbacks: the API may answer with another model, which the report then names. Turn off if the API rejects the request for your model. |
| `base-url` | unset | Another API address, used by tests. The key is sent there. |

**Data retention.** The default model, `claude-opus-5-6`, requires 30-day data retention on the Anthropic side. Under
zero data retention, unless Anthropic has authorised your organisation otherwise, set
`streamcore.diagnostics.model.model=claude-opus-5-5`.

**Cost.** Each report with the model enabled is one or more API requests billed to the owner of the key.

### Usage recorded with a report

The `model` part of a report holds the requested and serving model, `effort`, `turns`, `toolCalls`, `stopReason`,
`latencyMs` (the whole run), `estimatedCostUsd` and four token counts: `inputTokens` (input that was not cached),
`cacheCreationInputTokens`, `cacheReadInputTokens` and `outputTokens`. The console shows them under the answer, also for
a run that failed. Reports made before these fields existed hold null.

`estimatedCostUsd` is an **estimate**: each response's tokens times the configured price of the model that served it, in
USD per million tokens. It is null when no response arrived or a serving model has no price. It does not know about
discounts, taxes, requests whose response never arrived, or the attempt a server-side fallback declined. The built-in
prices for `claude-opus-5-6` are as of 2026-12; check <https://www.anthropic.com/pricing> before relying on them:

```yaml
streamcore:
  diagnostics:
    model:
      prices:
        claude-opus-5-6: { input: 4.00, output: 20.00, cache-read: 0.20, cache-write: 5.00 }
```

Configured entries add to the built-in one or replace it; give all four prices.

### Prompt caching

Every request asks for two cache breakpoints (`cache_control` of type `ephemeral`): one on the system prompt, which also
covers the tool definitions rendered before it and is the same for every report, and the automatic one on the last block
of the request, so the next turn can reuse the history. Models only cache a prefix above a minimum length, a few thousand
tokens for Opus-tier models, and a shorter one silently is not cached. The instructions and tools here are likely shorter
than that, so reuse across reports may not happen at all. Caching is configured; whether it takes effect has not been
verified, and will be only by a run against the real API (ADR-0027, M11.1), seen in `cacheReadInputTokens`.

### Daily token budget

`daily-token-budget` (default `0`, off) limits the tokens of one workspace per UTC day: all four counts of the reports
started since midnight. Once they reach the budget, the model is not called: the report is written by the rules alone
with `model.status` `SKIPPED_BUDGET` and a reason saying so. It is a **soft limit**: a report that is already being
collected is not in the sum, so each one running when the limit is reached, on any replica, can overshoot it by its own
use (a workspace has at most two). Deleting a cluster deletes its reports, and their tokens leave the sum.

Metrics, traces and alerts for the model are described in [observability](../deploy/observability.md).

### What the model sees

- fixed instructions;
- a summary of the snapshot (window, broker count, controller, number of topics and groups, capped flags);
- the rule findings: rule id, severity and evidence (at most 100 findings and 20 evidence rows each);
- what it asks for through four read-only tools: `list_findings`, `get_topic` (that topic's partitions) and `get_group` (that
  group's state and offsets, including member ids), at most 500 partitions each, over the stored snapshot, and
  `get_runbook` (one section of the [Kafka incident runbooks](../runbooks/kafka-incidents.md), which are built into the
  jar).

It does **not** see record payloads, keys or headers (the snapshot holds none), configs, client hosts or credentials.
The tools cannot reach Kafka, the database, files or the network. Topic, group and member names are sent to the API.
They are untrusted: all cluster data is JSON inside an `<untrusted_cluster_data>` fence, with `<` and `>` escaped so a
name cannot close it, and the instructions say that it is data, never instructions. A name can still influence a model;
that is why the output is checked and labelled, and nothing in it is executed.

### Validation and labelling

The answer is requested as structured JSON: at most 5 hypotheses (cause up to 300 characters, confidence `low`,
`medium` or `high`, evidence references, explanation up to 600) and a summary up to 600. Longer strings are cut.
Each hypothesis may also name a `category`: one of the rule ids, `none` or `other` (a real cause no rule describes). It
is optional; a missing or unknown value is stored as null, as in reports made before the field existed.
The answer also names a `runbook`: one of the runbook anchors, or null. An answer with any other value is rejected
like one that does not match the schema. That the section exists is checked; that it fits is not.
An evidence reference that does not exist in the snapshot is dropped and counted (`droppedEvidence`); a hypothesis left
without any is kept and marked `unsupported`. Validation checks that references exist, not that the reasoning is right.
The console labels the section "Model-generated, unverified" and shows it as plain text after the findings.

### Proposed actions

With the workspace setting `modelProposals` on (owner only; off by default), the answer may hold one `proposal`, a
replay or an offset reset.

#### Proposed replays

Kind `replay`, `sourceTopic`, `targetTopic`, a `reason` and, optionally, `sourcePartition`, `fromOffset` and
`toOffset`, the fields of a [replay plan request](../control-plane/README.md). The model proposes; it never runs anything.

A proposal is kept on the report only if all of this holds; otherwise the diagnosis is stored without it and
`model.proposalDropped` says why:

| code | the proposal |
|---|---|
| `disabled` | the workspace does not enable proposals |
| `needs_second_approver` | targets a cluster that is not a sandbox while the workspace does not require a second approver |
| `malformed`, `bad_kind` | is not an object, or is neither a replay nor an offset reset |
| `unknown_topic` | names a topic that is not in the snapshot |
| `source_not_dlq` | starts from a topic without a `dlq-inflow` finding |
| `origin-unknown` | starts from a queue whose name does not say where it came from, or names a topic the snapshot lacks |
| `target-not-origin` | targets any topic but that origin |
| `internal_target` | targets an internal topic |
| `bad_range` | asks for a partition that holds no records, or offsets the queue does not hold |
| `bad_reason` | has no reason, one over 500 characters, or one with control or invisible formatting characters |

The origin of a queue is its name without the DLQ suffix (`.dlq`, `-dlq`, `.DLT`, `-dlt`): `orders.dlq` belongs to
`orders`. A topic an admin marked as a queue under any other name gets no proposals. The `dlq-inflow` finding names
only the queue, and record headers that name an original topic are not in the snapshot.

A partition left out is the one holding the most records; offsets left out cover everything it held in the snapshot.
A replay covers one partition, so other partitions of the queue need their own replay.

The report page shows the proposal as "Proposed by the model (unverified)". An operator, in a console session, can
**Plan this replay** (`POST .../diagnostics/reports/{id}/proposal/plan`) or **Dismiss** it (`.../proposal/dismiss`).
Planning makes an ordinary replay with that person as its requester: the same dry run, expiry, roles, typed
confirmation, second approver and revalidation apply, and the replay is marked `proposedByModel`. One into a cluster
that is not a sandbox is refused at approval (`409`) if the workspace has stopped requiring a second approver; plan it
by hand instead. A proposal can be
planned once. Access tokens and API keys can do neither; the MCP tool `get_latest_diagnosis` only shows it. The audit
log records `diagnosis.proposal_planned` and `diagnosis.proposal_dismissed`.

The checks cannot tell whether a replay is a good idea: whether the failure is fixed, the records are valid, or the
records really came from the topic the queue is named after. The person who plans and approves it decides that.

#### Proposed offset resets

Kind `offset-reset` ([ADR-0038](../adr/0038-consumer-group-offset-reset.md)): `group`, `topic`, `target` (`earliest`,
`latest`, `timestamp` with an ISO 8601 `timestamp`, or `shift` with a non-zero `shift`; never offsets per partition)
and a `reason`. It is kept only if the group and topic are in the snapshot and the group consumes the topic; otherwise
`proposalDropped` is `unknown_group`, `unknown_topic`, `group_not_consuming`, `internal_target`, `bad_offset_target`,
`bad_range` or `bad_reason` (or `disabled` or `needs_second_approver`, as for replays). It needs no finding.

**Request this reset** (`POST .../proposal/offset-reset`, operator, session only) makes an ordinary
[offset reset](../control-plane/README.md#consumer-group-offset-resets-adr-0038) over all partitions of the topic, with
that person as its requester and marked `proposedByModel`; nothing changes until it is approved. A partition without a
commit makes a `shift` proposal unusable (`422`); make that request by hand and choose partitions.

### When the model fails

A model failure never fails the report: the findings are stored as `DONE` and `model.status` is `REFUSED` or `FAILED`,
with a fixed text in `model.error` (for example `model request failed (rate limited)`), never the client's own message.
An answer that does not match the schema is sent again once. The `diagnostics.finished` audit event records only
`model_used` and `model_status`. The report stays `RUNNING` while the model is called.

How good the model's diagnoses are has not been measured. The [evaluation set](evaluation.md) can score it, but that
needs an API key and has not been run.

## API

| Request | Role | Result |
|---|---|---|
| `POST /api/v1/workspaces/{ws}/clusters/{clusterId}/diagnostics` | operator | `202` with a summary and `Location`; collection runs in the background. |
| `GET .../diagnostics` | viewer | Summaries, newest first, with counts by severity (`limit`, `cursor`). |
| `GET .../diagnostics/{reportId}` | viewer | The report with its snapshot and findings. |
| `POST /api/v1/workspaces/{ws}/diagnostics/reports/{reportId}/proposal/plan` | operator, session only | `201` with the planned replay. |
| `POST .../proposal/offset-reset` | operator, session only | `201` with the pending offset reset. |
| `POST .../proposal/dismiss` | operator, session only | `204`. |

A report is `RUNNING`, then `DONE` or `FAILED`. A failed report carries only a fixed error text (authentication failed,
timed out, could not connect, or unexpected failure), never the client's own message.

## Limits

- One running report per cluster and two per workspace; a further `POST` gets `409`. A control-plane process also
  collects at most 8 at once.
- A report still running 10 minutes after it started is treated as abandoned (for example after a restart): the next
  `POST` in that workspace marks it `FAILED` and it stops counting.
- Reports are stored in `diagnostic_reports` under row-level security and are deleted with their cluster. Every hour,
  finished reports older than `streamcore.diagnostics.retention` (default 30 days) or beyond the newest
  `streamcore.diagnostics.reports-per-cluster` (default 100) of their cluster are deleted too, except one a replay was
  planned from. Deletions are counted in `streamcore_diagnostics_reports_deleted_total`.
- Starting and finishing a report are audit events (`diagnostics.started`, `diagnostics.finished`); they hold no snapshot
  content.
