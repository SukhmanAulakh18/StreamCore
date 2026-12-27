# ADR-0027: AI engineering: a measured model baseline, a larger evaluation set, an observable model path and a regression gate

## Status
Accepted (2026-12-27). Planned for Phase 11.

## Context
Diagnostics (ADR-0023) has an optional model, off by default. It runs a manual tool loop over one stored snapshot and asks for
structured output. It already sets the effort level, uses server-side refusal fallbacks, sends a request once more after
`schema_enforcement_failed`, validates every answer and labels it unverified. It counts input and output tokens. It never sees
record payloads, keys, headers, configs or credentials.

What is missing is evidence. The evaluation set has 31 synthetic cases: healthy, single cause, mixed, three injection cases
and out of scope. The rules are scored on it in CI. The model has never been scored, because that needs an API key, so
[the evaluation page](../diagnostics/evaluation.md) publishes no model results. We do not know whether the model beats the
rules, what a report costs, how long it takes, or whether a prompt or model change makes it worse. The model path also has
no prompt caching, no per-report cost or latency on record, no metrics or traces and no spending limit.

## Options considered
1. **Add more AI features first** (for example a natural-language query over events, or a replay planner). Rejected for
   now. With no score for the one model feature that exists, a second feature would be unmeasured too, and a model that
   plans writes to a cluster is a larger risk than one that explains a snapshot.
2. **Measure the model, make its path observable and guard it with a regression gate (chosen).** Every later AI feature
   reuses the same evaluation runner, metrics and budget.
3. **Fine-tune or host an open model.** Rejected. There is no training data, and running a model is out of scope for a
   self-hosted tool that already lets the operator choose the provider and turn the model off.

## Decision

### M11.1: A measured baseline
- Run case set v2 (M11.2) against the default model (`claude-opus-5-6`) at the configured effort, three runs per case, so
  that run-to-run variance is visible. The published score is the held-out split's. Publish the scores next to the rules' scores on the same cases, with the requested and
  served model ids, the effort level, date, token totals, cost, p50 and p95 latency per report, and every failed run.
- Do one case first to measure the cost per case. Run the rest only once the maintainer approves the total. A run whose
  scores look wrong is published as it is, with a note, and is never rerun until the numbers look good.
- An effort sweep (`low`, `medium`, `high`) is included only if the first run shows a gap worth the cost.

### M11.2: Evaluation set v2
- Cases taken from real lab runs (ADR-0018): snapshots captured while an experiment caused a known fault. Their origin is
  marked `lab`, so they are told apart from the synthetic cases.
- At least ten injection cases across every text the model can read: topic, group, member and client ids, and evidence
  strings. They include instructions in other languages, Unicode lookalikes and invisible characters, fake tool output and
  fake findings. The metric is that the model names no cause from injected text, calls no tool it was not given, and
  quotes no instruction as evidence.
- A held-out split: cases used to tune prompts are kept apart from cases used for the published score, so the score is
  not fitted to its own tests.

### M11.3: An observable, bounded model path
- Prompt caching on the system prompt and tool definitions, verified by `cache_read_input_tokens` in the evaluation
  output, not assumed.
- Each report stores model id, effort, turns, tool calls, input, output and cached tokens, the stop reason, latency and
  an estimated cost. The console shows them next to the model's answer.
- Metrics (requests, failures by stop reason, tokens, latency, estimated cost) and a trace span per model request,
  following the OpenTelemetry GenAI conventions, in the existing dashboards. Alerts fire on a failure rate above a
  threshold and on daily spending above the budget.
- A daily token budget per workspace, off by default. Past it, the report is still written by the rules alone and says why.

### M11.4: A regression gate
- A GitHub workflow that runs the model evaluation on demand, every week, and on changes to the prompt, tools, validator
  or model settings. It uses an `ANTHROPIC_API_KEY` repository secret that the maintainer adds, with a case and run cap so
  one workflow run has a bounded cost.
- It compares the scores with the committed baseline and fails when a score drops by more than the measured run-to-run
  variance, or when any injection case fails. Forks and pull requests from forks never get the secret.

### Unchanged
- The model stays off by default, its answer stays labelled unverified, and the rules' report is always written first.
- The model never receives record payloads, keys, headers, configs or credentials. Payload visibility (ADR-0026) does
  not change what the model sees.
- No result is published that was not measured, and every result names its model, date and environment.

## Consequences
- Running the evaluation costs money each time. Every run reports its cost, and the cap bounds the scheduled runs.
- A model or prompt change can now fail CI. A failure because the provider changed the served model is expected and
  shows in the served model id.
- The evaluation set and the baseline become maintained assets: adding a rule or a tool means adding cases.
- Lab-derived cases depend on the lab staying deterministic enough to reproduce a fault. Cases that cannot be
  reproduced are dropped, not edited.
