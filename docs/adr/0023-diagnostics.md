# ADR-0023: Diagnostics: a telemetry snapshot, deterministic rules, an optional model, and a scored evaluation set

## Status
Accepted (2026-12-22). Implemented in Phase 8.

## Context
Phase 8 adds diagnostics. Today an operator can see topics, partitions, consumer-group lag and DLQs. They still have to work out the cause of a problem themselves. The roadmap asks for four things, in this order:
1. a structured telemetry interface;
2. deterministic rules, which ship in v0.1;
3. an optional LLM behind an interface, with read-only allowlisted tools;
4. an evaluation set of seeded incidents with known causes, scored for diagnosis accuracy and evidence citation.

Constraints that already exist:
- The control plane never writes to a customer cluster (ADR-0014).
- Credentials never appear in logs or AI reports (threat model T-3).
- Prompt injection through payloads, logs or topic names is threat T-12. Its listed mitigations are:
  - the model gets structured metrics, not payloads;
  - tools are read-only and allowlisted;
  - outputs are never executed;
  - untrusted text is fenced and labelled;
  - there are no automatic mutations;
  - the evaluation set includes seeded injection cases.
- Tenants are isolated by row-level security (ADR-0018).
- The project never fabricates numbers.

## Options considered
1. Send live cluster access to a model and let it investigate.
2. Rules only, with no model.
3. Collect a bounded, structured snapshot once. Run pure rules over it. Optionally hand the same snapshot and the rule findings to a model, whose only tools read that snapshot. Score both on a fixed set of incidents.

## Decision
Option 3. Option 1 breaks T-12: a model with live tools can be steered by a topic name into reading data it should not. Option 2 is what ships by default, but the roadmap asks for the model interface and an evaluation.

### Telemetry snapshot
- A `DiagnosticSnapshot` is a plain record. It holds:
  - cluster: broker count and controller;
  - per topic: partitions, leader, replicas, ISR, end offsets, and whether it is a DLQ;
  - per consumer group: state, members, assignments, committed offset and lag per partition.
- It holds **two samples**, taken a bounded interval apart: 15 s by default (three times Kafka's default 5 s auto-commit interval, so a healthy consumer is not mistaken for a stuck one), with a hard cap of 30 s. Rates and trends come from the difference between them: lag growth, a committed offset that does not move, a DLQ end offset that grows.
- **No record payloads, keys or headers, and no credentials**, ever. Topic, group and client names are the only free text, and they are treated as untrusted.
- The collector reads through the existing read-only Kafka gateway, with the same timeouts and limits as the inspect API. Large clusters are capped by the number of topics and groups; the snapshot records that it was capped, so it never claims to be complete when it is not.

### Rules
- A rule is a pure function from a snapshot to findings. Rules make no I/O and use no clock, so the same snapshot always gives the same report.
- A **finding** has:
  - a rule id and a severity (`critical`, `warning` or `info`);
  - a title and a plain-English explanation;
  - **evidence**: the exact references (topic, partition, group) and values it used, with the threshold it compared them to;
  - read-only next checks. These are text, never actions.
- The first rules:
  - offline (leaderless) partitions;
  - under-replicated partitions;
  - partition skew;
  - consumer lag that grows;
  - a stuck consumer (committed offset not moving while the end offset grows);
  - lag on a group with no members;
  - a group that is rebalancing in both samples;
  - partitions with no owner in a stable group;
  - DLQ inflow.
- Thresholds have documented defaults and can be configured.
- A healthy snapshot gives no warnings. That is tested.

### Reports, API and console
- `POST /api/v1/workspaces/{ws}/clusters/{clusterId}/diagnostics` collects a snapshot, runs the rules (and the model, if enabled) and stores a report. `GET` lists reports, and `GET .../diagnostics/{id}` reads one.
- Starting a report needs the `OPERATOR` role, because it costs calls to the cluster. Reading reports needs `VIEWER`.
- At most one collection runs per cluster at a time, and at most 2 per workspace.
- Reports go in a new table, `diagnostic_reports` (Flyway V8), under row-level security like every workspace table. Each one is audit logged. The stored snapshot is kept with the report, so a report can be explained and replayed later.
- The console has a Diagnostics page per cluster:
  - a run button and a report list;
  - findings grouped by severity;
  - evidence that links to the topic and group pages.

### Optional model
- `DiagnosisModel` is an interface. The default is `none`: no network call is made, and the report says that no model was used.
- An implementation for the Anthropic Messages API is enabled only by configuration. The API key comes from an environment variable. It is never logged, stored or put in a report.
- The model input is:
  - a summary of the snapshot as structured JSON (counts, window, whether it was capped);
  - the rule findings with their evidence;
  - fixed instructions.

  The model reads the rest of the snapshot through its tools. All cluster data is JSON inside a fence labelled as untrusted, with `<` and `>` escaped so no name can close the fence.
- The model's tools read only the stored snapshot: `get_topic`, `get_group`, `list_findings`. They make no live cluster calls, run no commands and change nothing.
- The output must be structured JSON: hypotheses, each with a cause, a confidence and evidence references. Validation drops any evidence reference that is not in the snapshot, and the report shows that it was dropped.
- The report labels the model's output as unverified and model-generated, beside the rule findings, which stay the primary result. Nothing in the output is ever executed.

### Evaluation set
- Seeded incidents are stored as snapshot fixtures, each with:
  - the known cause;
  - the evidence references a correct diagnosis must cite;
  - a label saying whether it is synthetic or captured from a lab run.
- The set includes:
  - healthy clusters (false-positive checks);
  - incidents with more than one cause;
  - prompt-injection cases (names that carry instructions).
- Scores:
  - top-1 cause accuracy;
  - recall of the cause in any finding;
  - evidence-citation precision and recall;
  - false findings on healthy cases.
- The rules are scored in the normal build, against a threshold set from their measured score, so a regression fails CI.
- The model is scored only when someone runs it with a key. Its results are published with the model id, date, settings and the case set's version. If it has not been run, no model numbers are published.

## Consequences
- Diagnostics are reproducible and testable without a cluster, because rules run on stored snapshots.
- The model cannot see payloads, credentials or anything outside the snapshot. It can still be wrong. That is why its output is labelled, its evidence is checked and it is scored.
- The rules can only find what they encode. Causes outside the rule set, for example application bugs, broker disk issues or client configuration, are reported as "no rule matched", not guessed.
- A snapshot is two samples over a few seconds, so slow trends need a longer window. That is a limit, not a hidden one: the report shows its window.
