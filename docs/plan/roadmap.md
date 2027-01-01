# Roadmap and milestone backlog

Single source of truth for phases (see `AUDIT.md` §1 and §3 for why this order differs from the original prompt). A phase is done only when its software works end to end, its tests pass in CI and its docs are updated. **Never move past a failed correctness gate.**

Legend: ✅ done · 🟡 in progress · ⬜ not started

## Phase 0: Requirements, threat model, decisions ✅
- ✅ PRD (`product/PRD.md`)
- ✅ Architecture (`architecture/ARCHITECTURE.md`)
- ✅ Technology selection (`architecture/technology.md`)
- ✅ Threat model (`security/threat-model.md`)
- ✅ Data model and API proposal (`architecture/data-model-and-api.md`)
- ✅ ADRs 0001–0009
- ✅ Repository, contributor guide, CI

## Phase 1: Single-node durable log ✅
| Item | Acceptance criteria | Status |
|---|---|---|
| Binary record format v1 | Round-trips; any flipped bit is detected; unknown version is rejected | ✅ `RecordFormatTest` |
| Append-only log with offsets | Offsets start at 0 and increase by 1; batches are atomic in validation | ✅ `LogTest` |
| CRC32C | Checked on every read and on recovery | ✅ |
| Segment rotation | Rolls by size; sealed segments are flushed before the roll | ✅ |
| Sparse index + binary search | Read returns the exact offset for every offset in a multi-segment log | ✅ |
| Restart recovery | Torn tail, partial length, garbage and corrupt tail are truncated; offsets continue | ✅ `RecoveryTest` |
| Explicit corruption handling | Sealed-segment damage and segment gaps fail loudly; the index is rebuilt when stale | ✅ |
| Retention | By size and by age; the active segment is never deleted | ✅ `RetentionTest` |
| Concurrency (basic) | 4 writers and 2 readers: unique contiguous offsets, per-writer order, no partial reads | ✅ `ConcurrencyTest` |
| Model-based test | Random append, batch, reopen and read sequences match an in-memory list | ✅ `LogPropertyTest` (found and fixed one bug) |
| Runnable demo | `./gradlew :engine:run` writes, reopens, verifies and reads back | ✅ |

**Remaining Phase 1 debt (tracked, not blocking):** a jcstress check of the `endOffset` publication.

## Phase 2: Concurrency, partitions, networking ✅
| Item | Acceptance criteria | Status |
|---|---|---|
| Topics and partitions | Create a topic with N partitions; a key hashes to a stable partition; offsets are local to each partition; ordering tests per partition | ✅ (BrokerTest, PartitionerTest) |
| Bounded producer queue + group commit | Queue full → the request is rejected with a retriable error (never unbounded growth); one fsync covers many concurrent producers; memory stays bounded under a 10× overload test | ✅ (PartitionWriterTest, BrokerProduceTest) |
| Network protocol v1 | Produce, fetch, metadata, health, commit/fetch offset; maximum frame size, timeouts, connection limit; fuzz test with no crash or hang | ✅ (`CodecTest`, `CodecFuzzTest`, `ServerTest`) |
| Consumer offsets | Commits survive a restart; at-most-once vs at-least-once demonstrated by tests and documented | ✅ (ConsumerOffsetsTest, DeliverySemanticsTest) |
| Kill -9 crash test | Child process killed during appends; after restart every acknowledged record under `EVERY_APPEND` is present | ✅ `CrashRecoveryTest` |
| Graceful shutdown | In-flight requests finish or fail cleanly within a deadline | ✅ (`ServerTest`) |

## Phase 3: Local console + read-only Kafka inspection ✅
Spring Boot control plane, PostgreSQL with Flyway, a React console served by the control plane (ADR-0014, ADR-0015), Docker Compose (Kafka 4.x KRaft, Postgres, app). Single local user, no accounts yet.
- Register a cluster (the local Compose cluster works out of the box); test the connection.
- Topics and partitions page, event explorer (paged, filtered, redacted, truncated), consumer groups with lag; live lag over SSE.
- OpenAPI contract written first; Testcontainers integration tests; Playwright smoke test.
- **Gate:** `docker compose up` → the user sees the topics and lag of the bundled demo producer within 15 minutes, starting from a clean machine.
- **Status:** done. The gate passed in CI on 2026-12-19: on a fresh GitHub-hosted runner the `e2e` job built the images, started the Compose stack and passed the Playwright gate in about 2.5 minutes (CI run 50442732706). Covered by the control plane Testcontainers tests, console Vitest tests, demo producer tests and `e2e/tests/phase3-gate.spec.ts`.

## Phase 4: Accounts, workspaces, security baseline ✅
Registration and login, workspaces, roles, API keys (hashed, scoped, rotatable), credential encryption, audit log, SSRF guard, tenant isolation test suite. **Gate:** threat-model items T-1 to T-7 and T-13 verified by tests.
- **Status:** done on 2026-12-19. Each gate item has a named test in the threat model's "Verified by" column, and CI passed on the final Phase 4 commit (run 50510128805), including the Playwright gate for sign-in, API keys, invites, CSRF and audit. Known gap: T-2 has no DNS-rebinding test yet (addresses are not re-checked at connect time).

## Phase 5: Reliability lab, replay, DLQ ✅
Synthetic event generator; experiments (duplicate, delay, reorder across partitions, invalid schema, slow consumer, consumer crash, dependency failure through Toxiproxy, burst, saturation). Each has a configuration, a baseline, invariants, limits, logs, measurements, a report and cleanup. DLQ view; replay with dry run, sandbox default, approval and audit. UI and CLI. **Gate:** each experiment catches a seeded bug in the sample consumer.
- **Status:** done on 2026-12-20. `LabGateTest` runs each of the nine experiments with its seeded bug on (the mapped invariant must fail) and with no bugs (every invariant must pass); it passed in CI on a fresh runner, together with the replay, DLQ and lab API tests and the Playwright gate (CI run 50666989413). Limits that remain: the in-process crash is a thread-level kill (the consumer still leaves its group), `dependency_failure` shows lost records rather than an indefinitely stuck consumer, several experiments share a bug (nine experiments, seven bugs), and replay to SASL/TLS clusters and ranges near one million records were not exercised. See docs/lab/README.md and docs/control-plane/README.md.

→ **v0.1 public release** = Phases 0–5 + rule-based diagnostics (from Phase 8).

## Phase 6: Benchmarks, profiling, measured optimisation ✅
JMH suites (FileChannel vs mmap, batch sizes, buffer reuse, index vs scan); an end-to-end load generator that avoids coordinated omission (HdrHistogram); JFR and async-profiler reports; a published environment for every result. Optimise only what profiles show.
- **Status:** done on 2026-12-20 (ADR-0021). JMH suites and the open-loop load generator run in CI in smoke mode; full runs on the sandbox VM are published in `docs/benchmarks/results/` with their environment, error margins and JFR profile summaries. The first profile-backed optimisation, chunked segment reads, made sequential scans 6.4x faster at 100 B and 2.1x at 1 KiB, and random single-record reads 3.5x faster, all outside the error bars (CI run 50680193196). Not done: async-profiler (the sandbox kernel blocks perf events; JFR only), fsync-policy load runs, and a cause for the ~40 ms pause seen in every load run. All numbers come from one shared 4-core virtual machine.

## Phase 7: Experimental replication ✅
Leader and followers, leader epochs, high watermark, fencing stale leaders, divergent-log truncation; Ratis for election. Fault tests: partitions, kills, slow disks. A document lists the faults tolerated and the faults not tolerated.
- **Status:** done on 2026-12-21 (ADR-0022). A Ratis controller, pull-based replication with leader epochs, a high watermark and truncation of divergent logs, and a seeded fault test (`FaultTest`: kills including leader and controller, Raft partitions, fetch stalls, slow disks, with a history checker) that runs 5 seeds in the normal build and any number in `./gradlew :engine:faultSoak`. The final runs (320 seeds, 1565 faults, 113,404 acknowledged `acks=all` records) found no violation; the tolerated and not tolerated faults, the results and the environment are in `docs/engine/faults.md`. Not done, and listed there: real process crashes with lost page cache, network faults on the data ports, clock faults, retention with lagging followers, replicated consumer offsets, idempotent producers, and one unexplained non-convergence of a restarted follower in an earlier run (seed 1020, not reproduced). Experimental: not production-ready and not Kafka-compatible.

## Phase 8: Diagnostics ✅
Structured telemetry interface → deterministic rules (shipped in v0.1) → optional LLM behind an interface with read-only allowlisted tools → evaluation set of seeded incidents with known causes, scored for diagnosis accuracy and evidence citation.

- **Design:** [ADR-0023](../adr/0023-diagnostics.md).
- **M8.1, telemetry and rules:** a two-sample `DiagnosticSnapshot` (no payloads, no credentials), pure deterministic rules with cited evidence, stored reports (Flyway V8, row-level security, audit), the REST API and a console Diagnostics page.
- **M8.2, optional model:** the `DiagnosisModel` interface, `none` by default; an Anthropic Messages implementation enabled only by configuration; tools that read only the stored snapshot; untrusted names fenced; evidence references validated; output labelled as unverified.
- **M8.3, evaluation set:** seeded incident fixtures (healthy, single cause, mixed causes, prompt injection) with known causes and required evidence; accuracy and citation scores; a CI gate for the rules; model scores published only from real runs, with their settings.
  - Status: cases and rules gate done; model scored only when run with a key. See [evaluation](../diagnostics/evaluation.md).
- **Status:** done on 2026-12-22 (ADR-0023). Rule-based reports with cited evidence in the API and the console; an optional model, off by default, that reads only the stored snapshot and whose answer is labelled unverified; and 31 synthetic incidents that score the rules in every build. The evaluation found one false positive in `consumer-lag-growing`, fixed by scaling it with throughput. Rules on case set v1: main cause right in 0.774 of cases, cause recall 0.880, cause precision 1.000, no false alarms on the 6 healthy cases. Not done, and listed in the evaluation docs: model scores (the model evaluation has not been run with an API key), incidents captured from real lab runs, and ranking causes in mixed incidents (the main cause is wrong in 4 of 5).

## Phase 9: Deploy, observe, harden ✅
Production images, OpenTelemetry, Prometheus and Grafana dashboards, backups, secrets, HTTPS, Terraform for one small environment with budget alerts, runbooks, SDK and CLI, API docs, a security test pass, published benchmark results.

- **Design:** [ADR-0024](../adr/0024-deploy-observe-harden.md).
- **M9.1, observability and images:** Prometheus metrics on a separate management port with fixed labels, OpenTelemetry traces over OTLP when configured, structured JSON logs with trace ids, a Compose `observability` profile (Collector, Prometheus, Grafana) with provisioned dashboards and alerts, hardened images with an SBOM and a scan in CI.
  - Status: implemented on 2026-12-22, see [observability](../deploy/observability.md).
- **M9.2, production stack:** a one-host Compose stack behind Caddy (HTTPS, HSTS), file-based secrets, a production profile that refuses unsafe defaults, encrypted backups with a restore drill test, and runbooks.
  - Status: implemented on 2026-12-22 and exercised locally with a test certificate; not run on AWS, with a public certificate or with S3. See [production stack](../deploy/production.md).
- **M9.3, Terraform:** one small environment (VM, firewall, backup bucket, budget alert), validated in CI and never applied from it.
  - Status: written and checked statically (format, validate, checkov); not applied in a real AWS account. See [deploy on AWS](../deploy/aws.md).
- **M9.4, API docs, CLI and SDK:** static API docs, personal access tokens, a Java CLI and its client library.
  - Status: implemented on 2026-12-22; API docs build, tokens, CLI and Java client checked locally. See [CLI](../cli/README.md) and [API reference](../api/README.md).
- **M9.5, security and benchmarks:** an OWASP ZAP baseline and API scan in CI, a threat-model review with a test for each control, and one page of published benchmark results.
  - Status: done on 2026-12-25. The ZAP scan runs in CI and finds no High or Medium alert; the [review](../security/review-2026-12.md) maps T-1 to T-22 to their tests and lists five gaps. The image scan finds no HIGH or CRITICAL vulnerability. Backups raise `BackupStale` when they stop. [Benchmark results](../benchmarks/results.md) collects every published measurement with its source.
- **Status:** done on 2026-12-26 (ADR-0024). A one-host production stack behind Caddy with file secrets, a guard against unsafe defaults, encrypted backups and a restore drill; metrics, traces, logs, dashboards and alerts; scanned images with an SBOM; Terraform for one small AWS environment; personal access tokens, a CLI, a Java client and static API docs; a ZAP scan and a threat-model review in CI. The security pass also led to two high watermark fixes in the experimental engine and to replacing jqwik. Not done, and listed in the linked docs: nothing has been applied in a real AWS account or run with a public certificate or S3, alerts are not delivered anywhere (no Alertmanager), the five review gaps (two Medium: payload reads by every member, and no Gradle dependency verification or CodeQL), and the CI fault failure of 2026-12-25, which was not reproduced.

## Phase 10: Public release and iteration 🟡
External testers (goal: 5, then 50), feedback loop, documented known limitations.

- **Design:** [ADR-0025](../adr/0025-public-release.md).
- **M10.1, release artifacts:** one version from the Git tag, a changelog, and a release workflow that publishes multi-arch images by digest with build provenance and an SBOM, plus the CLI jar and checksums. Only the maintainer tags.
  - Status: done on 2026-12-29. [0.2.0](https://github.com/SukhmanAulakh18/StreamCore/releases/tag/v0.2.0) is the first release: both images for amd64 and arm64 with provenance, SBOMs, the CLI jar and `SHA256SUMS`, published from the commit CI passed. 0.1.0 was prepared but never tagged.
- **M10.2, quickstart:** one page from `git clone` to topics and consumer lag, whose commands CI runs from a clean checkout. Status: [the page](../quickstart.md) and its CI job (`scripts/quickstart-check.sh`) are written; the `quickstart` CI job runs it from a fresh clone on every push, and passes. Status: done.
- **M10.3, feedback loop:** issue forms (bug, quickstart report, feature), a code of conduct, a support page and a triage guide. No telemetry.
  - Status: done. Three issue forms, [CODE_OF_CONDUCT.md](../../CODE_OF_CONDUCT.md), [SUPPORT.md](../../SUPPORT.md) and the [triage guide](../triage.md). No report has come in yet.
- **M10.4, known limitations:** one page with everything recorded as not done or not verified, linked from the README, the quickstart and the release notes.
  - Status: done. [The page](../known-limitations.md) is linked from all three.
- **M10.5, tester rounds:** 5 testers, then 50. Results are published only from real reports. The phase is done when a release is out and 5 reports are recorded, with the 15-minute onboarding measure reported from them.
  - Status: not started. 0.2.0 is out and can be tried without installing anything in [GitHub Codespaces](../deploy/codespaces.md); no tester report has been recorded.

## Phase 11: AI engineering 🟡
Measure the optional diagnosis model, make its path observable and bounded, and guard it with a regression gate.

- **Design:** [ADR-0027](../adr/0027-ai-engineering.md).
- **M11.1, baseline:** case set v2 against the default model, scored on its held-out split, three runs per case, with scores next to the rules', tokens, cost and latency. The cost of one case is measured and approved before the full run.
  - Status: not started. The `Model evaluation` workflow is ready, but has never run: the repository has no `ANTHROPIC_API_KEY` secret. Order: one case to measure its cost, then the held-out split with 3 runs, then commit `model-baseline.json` for M11.4.
- **M11.2, evaluation set v2:** cases from real lab runs, at least ten injection cases across every text the model reads, and a held-out split for the published score.
  - Status: done on 2026-12-27. 45 cases (6 captured from real lab runs, 11 injection cases), a fixed held-out split of 13, and an injection metric for any system. The rules pass all 11 injection cases; the lab cases exposed two real rule misses, recorded in [the evaluation](../diagnostics/evaluation.md).
- **M11.3, observable model path:** prompt caching checked by cached-token counts, per-report tokens, latency and cost in the console, GenAI metrics and traces with alerts, and an optional daily token budget per workspace.
  - Status: done on 2026-12-27. Prompt caching with a byte-stable prefix, per-report tokens, latency and estimated cost in the API and console, GenAI spans and metrics with two alerts, and an optional daily token budget. Whether caching takes effect is measured only by M11.1.
- **M11.4, regression gate:** a workflow that runs the model evaluation weekly and on prompt or model changes, with a bounded cost, and fails on a score drop beyond the measured variance or on any failed injection case.
  - Status: built on 2026-12-29, not yet running. The `gate` job runs weekly and on pushes that change the model path, rules, runbooks, cases or scoring, capped at 30 cases; it fails on a drop beyond each score's tolerance, a failed injection case or a case without an answer ([how it works](../diagnostics/evaluation.md#model-regression-gate-m114)). Tested with a fake model. Until M11.1 commits a baseline it skips and costs nothing.
- **Agent access:** [ADR-0028](../adr/0028-agent-access-mcp.md), from the [research note](../research/enterprise-and-ai-2026.md).
- **M11.5, MCP server:** a read-only, stateless MCP endpoint behind personal access tokens, with the token's workspace and role, no payloads or credentials, every call audited.
  - Status: done on 2026-12-28. `POST /mcp` serves seven tools over MCP 2026-07-28 and the older initialize-based revisions to personal access tokens, with audit, metrics, a per-instance rate limit and a client config in the console; it is tested with the SDK clients, and no third-party assistant has been tried by hand.
- **M11.6, grounded fixes:** a `get_runbook` tool over the bundled runbooks, a validated runbook anchor in each diagnosis, and runbook precision in the evaluation.
  - Status: done on 2026-12-28. Nine [runbook sections](../runbooks/kafka-incidents.md) are built into the jar; each rule finding links its own, and the rules score 0.857 runbook precision and recall on case set v2. The model's runbook scores are unmeasured until M11.1 runs, and no runbook step has been exercised against a broken cluster.
- **M11.7, proposed actions:** the model may propose a replay or an offset reset, which a person submits through the existing role, second-approver and audit checks; off by default.
  - Status: done, replays on 2026-12-28 and offset resets on 2027-01-01 ([ADR-0038](../adr/0038-consumer-group-offset-reset.md)). Tested with a fake model. The model's proposal scores are unmeasured until M11.1 runs.
- **M11.8, cause ranking:** the main cause of a mixed incident comes first, by links between findings that share an object ([ADR-0030](../adr/0030-cause-ranking.md)).
  - Status: done on 2026-12-28. On case set v2 (53 synthetic and lab cases) the main cause is right in 0.925 overall and 0.905 held out, from 0.736 and 0.619 with the old order on the same cases; 12 of 13 mixed cases. The cases are few and mostly written with the ranking ([evaluation](../diagnostics/evaluation.md#cause-ranking)).
- **Done when:** model results are published from real runs, the gate runs in CI, and the model path's tokens, cost and failures are visible on the dashboards. The MCP server and grounded fixes are covered by the access table, ZAP, the threat model and the evaluation.

## Phase 12: Enterprise identity and integrations 🟡
Single sign-on, a second factor, provisioning and outbound notifications, so a company can adopt StreamCore under its own identity and alerting.

- **Design:** [ADR-0029](../adr/0029-enterprise-identity-and-integrations.md).
- **M12.1, OIDC single sign-on:** providers in configuration, the same server-side session, users matched by issuer and subject, allowed domains, and a per-workspace "require single sign-on" with an owner fallback.
  - Status: done on 2026-12-28. Tested against an in-test provider, not against a real one by hand ([single sign-on](../auth/sso.md)).
- **M12.2, second factor:** TOTP with hashed recovery codes and a per-workspace requirement; passkeys after.
  - Status: TOTP done on 2026-12-28 ([second factor](../auth/mfa.md)); passkeys done on 2027-01-01 ([ADR-0037](../adr/0037-passkeys-as-a-second-factor.md)). TOTP is tested against the RFC 6238 vectors, not against an authenticator app by hand. Passkeys: Tested with a software authenticator, not with a real device.
- **M12.3, SCIM 2.0:** users and groups per workspace; deprovisioning revokes sessions, tokens and keys in one transaction.
  - Status: done on 2026-12-28. Tested with Entra ID and Okta request shapes written from memory, not against either provider ([SCIM](../auth/scim.md)).
- **M12.4, signed webhooks:** HMAC-signed events from a Postgres outbox with retries, Slack and PagerDuty formats, and the cluster address checks on every target.
  - Status: done on 2026-12-28. Signed JSON, Slack and PagerDuty formats from a Postgres outbox; no audit anchor event, because the check runs outside the application ([webhooks](../webhooks.md)).
- **Done when:** each flow has integration tests against a local identity provider or receiver, the threat model covers T-25 to T-27, and the docs explain the setup.

## Usability ✅
Gaps found by using the product as a new user.

- CLI replay commands, a QR code for second-factor setup, operator reset of a lost second factor or password, diagnostic report retention, a stricter common-password check and working CLI examples.
  - Status: done on 2026-12-28. The QR code was not scanned with a real authenticator app, and the operator command was not run through `docker compose` on either stack.
- Topic creation and a replay target picker, account name and email changes, workspace deletion, redaction of common personal fields, and a diagnosis fix for slow consumers reported as stalled.
  - Status: done on 2026-12-28. Tested with Testcontainers and console tests; not walked through again on the demo stack in a browser.
