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
| `consumer-lag-growing` | warning | A group's total lag rose, by at least `lag-growth-min` and by at least `lag-growth-share-min` of the records produced to its partitions in the window, to at least `lag-min`. | `lag-growth-min` 100, `lag-min` 1000, `lag-growth-share-min` 0.05 |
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
| `max-retries` | `2` | Retries by the SDK, 0 to 2. |
| `fallbacks` | `true` | Server-side refusal fallbacks: the API may answer with another model, which the report then names. Turn off if the API rejects the request for your model. |
| `base-url` | unset | Another API address, used by tests. The key is sent there. |

**Data retention.** The default model, `claude-opus-5-6`, requires 30-day data retention on the Anthropic side. Under
zero data retention, unless Anthropic has authorised your organisation otherwise, set
`streamcore.diagnostics.model.model=claude-opus-5-5`.

**Cost.** Each report with the model enabled is one or more API requests billed to the owner of the key. The report shows
the number of requests (`turns`) and the input and output tokens.

### What the model sees

- fixed instructions;
- a summary of the snapshot (window, broker count, controller, number of topics and groups, capped flags);
- the rule findings: rule id, severity and evidence (at most 100 findings and 20 evidence rows each);
- what it asks for through three read-only tools over the stored snapshot: `list_findings`, `get_topic` (that topic's
  partitions) and `get_group` (that group's state and offsets, including member ids), at most 500 partitions each.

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
An evidence reference that does not exist in the snapshot is dropped and counted (`droppedEvidence`); a hypothesis left
without any is kept and marked `unsupported`. Validation checks that references exist, not that the reasoning is right.
The console labels the section "Model-generated, unverified" and shows it as plain text after the findings.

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
