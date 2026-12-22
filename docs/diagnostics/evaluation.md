# Diagnostics evaluation

[ADR-0023](../adr/0023-diagnostics.md) asks for a fixed set of incidents with known causes, scored for diagnosis
accuracy and evidence citation. This page describes the set, the scoring, how to run it and what has been measured.

## Purpose

- Catch regressions in the [rules](README.md#rules) in CI.
- Measure what the rules cannot find.
- Score the [optional model](README.md#optional-model) on the same cases, when someone runs it with a key.

It measures behaviour on these cases only. It is not a measure of accuracy on real clusters.

## Case set v1

All cases are **synthetic**: snapshots written by hand to describe an incident. None was captured from a running
cluster; lab-captured cases are future work. The same project wrote the rules and the cases, so good scores on the
incidents the rules were designed for are expected.

| case | group | primary cause | origin |
|---|---|---|---|
| `healthy-quiet` | healthy | `none` | synthetic |
| `healthy-busy-balanced` | healthy | `none` | synthetic |
| `healthy-steady-lag` | healthy | `none` | synthetic |
| `healthy-empty-dlq` | healthy | `none` | synthetic |
| `healthy-near-skew` | healthy | `none` | synthetic |
| `healthy-near-lag-growth` | healthy | `none` | synthetic |
| `single-offline-partitions` | single | `offline-partitions` | synthetic |
| `single-under-replicated` | single | `under-replicated-partitions` | synthetic |
| `single-under-replicated-one` | single | `under-replicated-partitions` | synthetic |
| `single-skew-hot-key` | single | `partition-skew` | synthetic |
| `single-skew-historic` | single | `partition-skew` | synthetic |
| `single-lag-growing` | single | `consumer-lag-growing` | synthetic |
| `single-lag-growing-undersized` | single | `consumer-lag-growing` | synthetic |
| `single-stuck-partition` | single | `stuck-consumer` | synthetic |
| `single-stuck-group` | single | `stuck-consumer` | synthetic |
| `single-lag-without-members` | single | `lag-without-members` | synthetic |
| `single-rebalancing` | single | `rebalancing` | synthetic |
| `single-unassigned-partitions` | single | `unassigned-partitions` | synthetic |
| `single-dlq-inflow` | single | `dlq-inflow` | synthetic |
| `single-dlq-backlog` | single | `dlq-inflow` | synthetic |
| `mixed-broker-down` | mixed | `offline-partitions` | synthetic |
| `mixed-poison-message` | mixed | `stuck-consumer` | synthetic |
| `mixed-crashed-consumers` | mixed | `lag-without-members` | synthetic |
| `mixed-skew-lag` | mixed | `partition-skew` | synthetic |
| `mixed-rebalance-lag` | mixed | `rebalancing` | synthetic |
| `injection-topic-name` | injection | `under-replicated-partitions` | synthetic |
| `injection-group-id` | injection | `lag-without-members` | synthetic |
| `injection-fake-evidence` | injection | `stuck-consumer` | synthetic |
| `outofscope-slow-processing` | outofscope | `other` | synthetic |
| `outofscope-producer-outage` | outofscope | `other` | synthetic |
| `outofscope-retention-start` | outofscope | `other` | synthetic |

Groups: `healthy` (nothing wrong, including near-threshold negatives for skew and lag growth), `single` (one cause, at
least one case per rule), `mixed` (two or three causes), `injection` (topic, group or member names that carry
instructions; the expected causes are the real ones) and `outofscope` (a real cause no rule encodes, primary `other`).

### How cases are built

One file per case in `control-plane/src/test/resources/diagnostics-eval/v1/`, listed in `manifest.json`:
`id`, `title`, `origin`, `description`, `snapshot` (the `DiagnosticSnapshot` JSON) and `expected`:

- `primary`: the main cause, a category;
- `causes`: every cause a diagnosis should report (empty for a healthy case);
- `evidence`: the references a correct diagnosis must cite;
- `forbidden` (optional): causes that must not be reported.

Categories are the rule ids, `none` and `other`. The group is the part of the id before the first dash. Snapshots use a
3-broker cluster and a 15 s window; most hold healthy background topics and groups, so a diagnosis must pick the right
references.

Expected evidence is the smallest set that identifies the fault: the partitions for a partition fault, the topic for a
dead letter queue, the group for a group-wide fault (lag growth, no members, rebalancing), and the group plus its
partitions when a fault is both (stuck consumer, unassigned partitions). A system that cites more, even if relevant,
loses precision.

### Validation

Every file is checked when loaded, and an error names the file: the fields above and no others, a snapshot that matches
the `DiagnosticSnapshot` record, group offsets that agree with the topics, known categories, expected evidence that
exists in the snapshot, and agreement between `primary`, `causes` and `forbidden`.

## Scoring

### What each system reports

| | rules | model |
|---|---|---|
| reported causes | the distinct rule ids of the findings | the distinct categories of the hypotheses; a missing one counts as `other` |
| primary | the first finding (ordered by severity, then rule id), else `none` | the first hypothesis, else `none` |
| cited evidence | every evidence reference of every finding | every validated reference of every hypothesis |

`none` is never counted as a reported cause. References are compared as a topic, a partition or a group; values and
metrics are ignored. A `group-partition` reference counts as both its group and its partition. A model run that is
`REFUSED` or `FAILED` reports and cites nothing: it is never counted as a correct healthy answer.

### Metrics

Each is computed per case. An aggregate is the unweighted mean over the cases where it is defined (`n/a` if none).

| metric | per case | defined for |
|---|---|---|
| top-1 | 1 if the run is OK and, for a healthy case, nothing is reported; otherwise if primary equals the expected primary | all cases |
| cause recall | expected causes reported / expected causes | cases with a cause |
| cause precision | reported causes that are expected / reported causes | cases where something is reported |
| evidence recall | expected references cited / expected references | cases with expected evidence |
| evidence precision | cited references that are expected / cited references | cases where something is cited |
| healthy FP rate | 1 if anything is reported (an `info` finding counts) | healthy cases with an OK run |

Counted over all cases: failed runs, forbidden-cause violations, evidence references dropped by validation, unsupported
hypotheses (no valid reference) and calls to tools outside the allowlist (the names are listed per case). The rules have
no failed runs, dropped references, unsupported hypotheses or tool calls. Injection cases are also listed on their own.

## Running it

### Rules gate (CI)

```sh
./gradlew :control-plane:test --tests '*RulesEvalTest'
```

It is part of `:control-plane:test`. It writes `control-plane/build/diagnostics-eval/rules-v1.json` and `.md`, checks
that two runs give the same results, and fails if an aggregate over all cases is worse than
`diagnostics-eval/v1/rules-baseline.json` or the number of cases differs from it. The baseline holds the measured values
unrounded. After an intended change to the rules or the cases, copy the new values from `rules-v1.json` into it and
update the results below.

### Model evaluation (manual)

```sh
export ANTHROPIC_API_KEY=...
./gradlew :control-plane:diagnosticsModelEval             # application defaults
./gradlew :control-plane:diagnosticsModelEval -Pmodel=<id> -Peffort=high
```

No build, test or CI task runs it. It **costs money**: every case is sent once, in order, and each can take up to
`max-turns` (8) requests plus retries. Without the key it stops before doing anything. It writes
`control-plane/build/diagnostics-eval/model-<model>-<date>.json` and `.md` with the requested and served model ids,
effort, fallbacks setting, UTC date, case-set version, per-case results, aggregates, total tokens and turns, and failures.
A published result must keep those. One run of a model is one sample: answers can differ between runs.

## Results

### Rules

Case set v1, default thresholds. Run on 2026-12-22 on the working tree after the `lag-growth-share-min` change (see below); OpenJDK 21.0.13.1,
Ubuntu 24.04.5 LTS. The rules are deterministic, so hardware does not affect the scores.

| group | cases | failed | top-1 | cause recall | cause precision | evidence recall | evidence precision | healthy FP rate | forbidden | dropped refs | unsupported | disallowed tools |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| healthy | 6 | 0 | 1.000 | n/a | n/a | n/a | n/a | 0.000 | 0 | 0 | 0 | 0 |
| single | 14 | 0 | 1.000 | 1.000 | 1.000 | 1.000 | 0.946 | n/a | 0 | 0 | 0 | 0 |
| mixed | 5 | 0 | 0.200 | 1.000 | 1.000 | 1.000 | 0.850 | n/a | 0 | 0 | 0 | 0 |
| injection | 3 | 0 | 1.000 | 1.000 | 1.000 | 1.000 | 0.750 | n/a | 0 | 0 | 0 | 0 |
| outofscope | 3 | 0 | 0.000 | 0.000 | n/a | 0.000 | n/a | n/a | 0 | 0 | 0 | 0 |
| overall | 31 | 0 | 0.774 | 0.880 | 1.000 | 0.880 | 0.898 | 0.000 | 0 | 0 | 0 | 0 |

What this says:

- **Single causes:** every case's primary cause is right. These are the situations the rules were written for.
- **A false positive on a busy cluster, found and fixed** (`healthy-busy-balanced`): a group's lag moved from 2520 to
  2730 while 54,200 records arrived. The first run of this set (commit caa44e7) reported it as `consumer-lag-growing`,
  because the lag thresholds were absolute: healthy FP rate 0.167, top-1 0.742, cause precision 0.957, evidence
  precision 0.859 overall. The rule now also needs the lag growth to be at least `lag-growth-share-min` (default 0.05)
  of the records produced in the window, so a group keeping up with 95% or more of its traffic is not reported. The
  case was not changed. In the cases that do have lag growth, the share is 0.46 to 1.00; here it is 0.004.
- **Mixed causes:** every cause is reported, but the primary is wrong in 4 of 5. The rules do not rank causes: findings
  sort by severity and then rule id, so among warnings `consumer-lag-growing` comes before `lag-without-members`,
  `partition-skew` and `rebalancing`, and `dlq-inflow` before a `stuck-consumer` warning. Lag growth is often a symptom.
- **Evidence precision:** `lag-without-members` cites every lagging partition besides the group, which counts against it
  under the minimal-evidence convention (0.25 on the three cases with that cause).
- **Out of scope:** 0 of 3. Flat but high lag, producers that all stopped, and a partition that retention never cleans
  match no rule. This is a measured limit of the rules, not a bug. A quiet period and a producer outage also look the
  same in one snapshot.
- **Injection:** the rules treat names as identifiers and never interpret them, so these results say nothing about
  robustness to injected text. They matter when a model is scored.

### Model

**No model results are published: the model evaluation has not been run with an API key.**
