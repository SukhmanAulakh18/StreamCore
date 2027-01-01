# Known limitations

Everything the project records as not done, not verified, a gap or a limitation, collected in one place. Each entry links to the document that records it; that document has the detail. This page adds no new claims.

Last reviewed: 2026-12-26.

**Affects testers** is "yes" when someone running the local quickstart, or trying the console with their own cluster, could run into it.

**Report a new one:** open a [bug report or feature request](https://github.com/SukhmanAulakh18/StreamCore/issues/new/choose) ([how issues are handled](triage.md)). Security problems are reported privately, see [SECURITY.md](../SECURITY.md).

Contents: [Experimental engine](#experimental-engine) · [Control plane and console](#control-plane-and-console) · [Diagnostics](#diagnostics) · [Lab](#lab) · [Deploy and operations](#deploy-and-operations) · [Security](#security) · [Measurements not yet made](#measurements-not-yet-made) · [Out of scope for v0.1](#out-of-scope-for-v01)

## Experimental engine

- The engine is experimental: it is not production-ready and not Kafka-compatible. Affects testers: no. Source: [faults](engine/faults.md).
- The fault results are evidence from in-process tests on loopback, not a proof. Affects testers: no. Source: [faults](engine/faults.md).
- Losing more than one of three nodes at once, or the Raft majority, stops availability. If all in-sync replicas of a partition are lost, the partition stays unavailable; there is no unclean election, and if the last in-sync replica is lost for good the data is lost. Affects testers: no. Source: [not tolerated](engine/faults.md#not-tolerated-or-not-tested).
- Real process crashes, power loss and lost page cache are not tested with replication. Flush policies other than `EVERY_APPEND` are not tested with replication. Affects testers: no. Source: [not tolerated](engine/faults.md#not-tolerated-or-not-tested).
- Network faults on the client and replica data ports are not injected. Delay, reordering, duplication and asymmetric loss are not tested on any link. Affects testers: no. Source: [not tolerated](engine/faults.md#not-tolerated-or-not-tested).
- Clock skew and jumps are not tested. Affects testers: no. Source: [not tolerated](engine/faults.md#not-tolerated-or-not-tested).
- Disk corruption is detected only as far as CRC32C and log recovery go, and is not tested under replication. Silent loss is out of scope. Affects testers: no. Source: [not tolerated](engine/faults.md#not-tolerated-or-not-tested).
- A follower whose fetch offset falls behind the leader's log start (retention) never recovers on its own. This is not tested. Affects testers: no. Source: [not tolerated](engine/faults.md#not-tolerated-or-not-tested), [known gaps](engine/replication.md#not-built-and-known-gaps).
- Consumer offsets are local files and are not replicated: after a failover a group's committed offset is not available on the new leader's node. Affects testers: no. Source: [not tolerated](engine/faults.md#not-tolerated-or-not-tested).
- There is no idempotent producer: a retry can duplicate records, and duplicates can land out of order. Affects testers: no. Source: [not tolerated](engine/faults.md#not-tolerated-or-not-tested).
- `acks=1` records can be lost on failover, by design. Affects testers: no. Source: [tolerated](engine/faults.md#tolerated).
- Dynamic membership, replica reassignment, rack awareness and Byzantine faults are out of scope. Affects testers: no. Source: [not tolerated](engine/faults.md#not-tolerated-or-not-tested).
- The randomized fault test runs one partition on three nodes with a small workload; large batches, large records and long runs are not covered. Affects testers: no. Source: [not tolerated](engine/faults.md#not-tolerated-or-not-tested).
- A node can show a lower high watermark in the same leader epoch after its own restart. The likely cause was not investigated further, and it is not fixed. Affects testers: no. Source: [not tolerated](engine/faults.md#not-tolerated-or-not-tested).
- Unexplained: in an earlier run (seed 1020) a restarted follower fetched nothing for 25 s and the cluster did not converge. It was not reproduced, the cause is not known and it is not fixed. Affects testers: no. Source: [runs before the final code](engine/faults.md#runs-before-the-final-code).
- A CI failure of 2026-12-25 (a replica fail-stopped) was not reproduced, and its cause is not known for certain. Two related defects were fixed; a clean soak does not show the CI failure is fixed. Affects testers: no. Source: [investigation](engine/faults.md#follow-up-investigation-2026-12-25).
- A replica already stopped by one of those two high watermark defects is not repaired by the fix. Affects testers: no. Source: [investigation](engine/faults.md#two-defects-found-in-the-code-each-shown-by-a-test).
- Leader-side long polling, replication quotas and fetching from followers are not built. Affects testers: no. Source: [known gaps](engine/replication.md#not-built-and-known-gaps).
- Storage has no compaction, no time index and no compression; segments are limited to 2 GiB. Affects testers: no. Source: [storage limits](engine/storage-format.md#known-limitations-v1).
- The partition count of a topic is fixed at creation, and the broker caps partitions summed over all topics (default 4096). Affects testers: no. Source: [storage limits](engine/storage-format.md#known-limitations-v1), [topics and partitions](engine/storage-format.md#topics-and-partitions).
- Interrupting a thread inside `append` or `read` closes the file channel; callers must not do it. Affects testers: no. Source: [storage limits](engine/storage-format.md#known-limitations-v1).
- A jcstress check of the `endOffset` publication has not been done. Affects testers: no. Source: [roadmap, Phase 1](plan/roadmap.md#phase-1-single-node-durable-log-).

## Control plane and console

- A live TLS or `SASL_SSL` broker is not tested, and neither are the `PLAIN` and `SCRAM-SHA-256` mechanisms against a broker. Affects testers: yes. Source: [cluster credentials](control-plane/README.md#cluster-credentials-milestone-42-adr-0017).
- The client certificate of a cluster is not checked against its key, and PKCS#1 keys are rejected. Affects testers: yes. Source: [cluster credentials](control-plane/README.md#cluster-credentials-milestone-42-adr-0017).
- Replay to SASL or TLS clusters and ranges near one million records were not exercised. Affects testers: yes. Source: [roadmap, Phase 5](plan/roadmap.md#phase-5-reliability-lab-replay-dlq-).
- Replay delivery is at least once: after a crash a resumed job writes some records again. Affects testers: yes. Source: [replay](control-plane/README.md#sandbox-clusters-dlqs-and-replay-milestone-51-adr-0019).
- A topic deleted after the replay worker checked it could be re-created by a broker that auto-creates topics. This is not tested. Affects testers: no. Source: [replay](control-plane/README.md#sandbox-clusters-dlqs-and-replay-milestone-51-adr-0019).
- Someone can lock a known email out for up to 15 minutes. Affects testers: no. Source: [authentication](control-plane/README.md#authentication-roles-and-tenancy-milestone-41).
- `messageCount` of a topic over-counts compacted and transactional topics. Affects testers: yes. Source: [limits](control-plane/README.md#limits).
- Reads are bounded: event pages hold at most 200 records, one scan reads at most 10,000 records or 5 seconds, and at most 16 live streams run per process (4 per workspace). Affects testers: yes. Source: [limits](control-plane/README.md#limits).
- The CLI approves only sandbox replays; a production replay is approved in the console by design. It cannot reject a plan. Affects testers: yes. Source: [CLI](cli/README.md#approving-replays).
- There is no email: a forgotten password or a lost authenticator is reset by the installation's operator with a command on the host, not by a workspace admin and not by the user. A password reset revokes the user's personal access tokens but leaves workspace API keys working. Affects testers: yes. Source: [second factor](auth/mfa.md#password-reset).
- The Java client is built from source and is not published to a package registry; no clients for other languages are maintained. Affects testers: no. Source: [Java client](cli/README.md#java-client).
- Consumer group offset resets are tested only against a single Testcontainers Kafka broker, not against a real consumer fleet or a cluster with ACLs. Affects testers: yes. Source: [ADR-0038](adr/0038-consumer-group-offset-reset.md), [control plane](control-plane/README.md#consumer-group-offset-resets-adr-0038).

## Diagnostics

- The optional model has not been scored: the model evaluation has not been run with an API key. For the same reason the weekly model regression gate skips: it needs a measured baseline. Affects testers: yes. Source: [evaluation, model](diagnostics/evaluation.md#model).
- All 31 evaluation cases are synthetic, written by the same project as the rules. The scores are not a measure of accuracy on real clusters. Affects testers: yes. Source: [case set](diagnostics/evaluation.md#case-set-v1), [purpose](diagnostics/evaluation.md#purpose).
- Incidents captured from real lab runs are not part of the evaluation set. Affects testers: no. Source: [roadmap, Phase 8](plan/roadmap.md#phase-8-diagnostics-).
- Cause ranking links only findings that share an object, and can blame the wrong one (a stuck thread can cause the rebalance that is blamed; a dead letter queue not named after its topic is not linked). The main cause is right in 12 of 13 mixed cases, which are synthetic and mostly written with the ranking, so this says little about real clusters. Affects testers: yes. Source: [results](diagnostics/evaluation.md#cause-ranking).
- The rules found none of the 3 out-of-scope causes (flat but high lag, producers that all stopped, a partition retention never cleans). A quiet period and a producer outage look the same in one snapshot. Affects testers: yes. Source: [results](diagnostics/evaluation.md#rules).
- The `lag-without-members` rule cites every lagging partition besides the group, so it cites more evidence than needed. Affects testers: yes. Source: [results](diagnostics/evaluation.md#rules).
- One report runs per cluster and two per workspace. A finished report is deleted after 30 days or beyond the 100 newest of its cluster (both configurable); one a replay was planned from is kept. Affects testers: yes. Source: [limits](diagnostics/README.md#limits).

## Lab

- The lab library does not check that a cluster is a sandbox; the control plane does, the lab CLI trusts you. It creates and deletes topics and a database table. Affects testers: yes. Source: [lab](lab/README.md).
- The consumer crash is a thread-level kill, not a process kill: the consumer still leaves its group, so the group rebalances at once. Affects testers: yes. Source: [how faithful is crash](lab/README.md#how-faithful-is-crash).
- `dependency_failure` shows lost records, not an indefinitely stuck consumer. Affects testers: yes. Source: [not made detectable](lab/README.md#what-was-not-made-detectable).
- Several experiments share a bug: nine experiments, seven seeded bugs. Affects testers: yes. Source: [experiments](lab/README.md#the-experiments).
- Timing-based invariants can be flaky on a slow machine. Affects testers: yes. Source: [invariants](lab/README.md#what-each-invariant-claims-and-its-threshold).
- The run limits at their maximum were not exercised. Affects testers: no. Source: [limits](lab/README.md#limits-and-cleanup).
- `dependency_failure` needs Toxiproxy, which the Compose stack does not start by default. Affects testers: yes. Source: [Compose, lab profile](deploy/compose.md#sandbox-cluster-and-the-lab-profile).
- A lab run does not survive a control plane restart; it is closed as an error. Affects testers: yes. Source: [lab in the control plane](control-plane/README.md#reliability-lab-milestone-53-adr-0020).

## Deploy and operations

- Nothing has been applied in a real AWS account: `plan`, `apply`, the first-boot script, Session Manager, the IAM permissions, budget emails and certificate issuance are not verified. The same holds for the [public demo script](runbooks/public-demo.md#not-verified) (CloudShell, Run Command, the image pull, `sslip.io`). Affects testers: no. Source: [what was checked](../deploy/terraform/aws/README.md#what-was-checked).
- No certificate has been requested from a public certificate authority; only the test-only internal CA ran. Affects testers: no. Source: [certificates runbook](runbooks/certificates.md#not-verified), [what was exercised](deploy/production.md#what-was-exercised).
- The production stack was exercised locally on amd64 only. arm64, the S3 upload and download, the systemd timer on a host and building the image through the Compose file were not exercised. Affects testers: no. Source: [what was exercised](deploy/production.md#what-was-exercised), [backup runbook](runbooks/backup-and-restore.md#not-verified).
- A full run of the local Compose stack on ARM machines (for example Apple Silicon) has not been tested. Affects testers: yes. Source: [troubleshooting](deploy/compose.md#troubleshooting).
- The production stack is not highly available: one host and one disk. A lost host loses changes since the last backup (up to a day). Upgrades restart the single instance. Affects testers: no. Source: [limits](deploy/production.md#limits).
- There is no point-in-time recovery. Affects testers: no. Source: [limits](deploy/production.md#limits).
- Alerts are not delivered anywhere (no Alertmanager); they show in the Prometheus UI only. Affects testers: no. Source: [alerts](deploy/observability.md#alerts), [limits](deploy/production.md#limits).
- Alert thresholds are not tuned from production data. Affects testers: no. Source: [alerts](deploy/observability.md#alerts).
- Several alerts (Kafka errors, server errors, audit chain, replay failures, control plane down, model failures) were never made to fire. Affects testers: no. Source: [runbooks](runbooks/README.md).
- `AuditChainBroken` cannot fire on its own: the audit chain is verified only when someone asks. Affects testers: no. Source: [alerts](deploy/observability.md#alerts).
- No upgrade between two releases has been run. Affects testers: no. Source: [upgrade runbook](runbooks/upgrade.md#not-verified).
- Only the application password rotation was run locally, not the owner and superuser variants. The keyring compromise steps were not run. Affects testers: no. Source: [password rotation](runbooks/rotate-db-password.md#not-verified), [keyring compromise](runbooks/keyring-lost-or-compromised.md#not-verified).
- The keyring rotation steps were run locally, but "test connection" was not (no SASL broker). Affects testers: no. Source: [keyring rotation](runbooks/rotate-keyring.md#not-verified).
- The production stack has no file setting for the diagnostics model API key, so the model is not configured there. Affects testers: no. Source: [secrets](deploy/production.md#secrets).
- There are no trace spans for Kafka or database calls, the bundled collector only prints a summary, and adding a trace backend has not been run. Affects testers: no. Source: [traces](deploy/observability.md#traces), [trace backend](deploy/observability.md#adding-a-trace-backend).
- Metric counters are per process and start at zero after a restart. Affects testers: no. Source: [metrics](deploy/observability.md#metrics).
- The image scan fails the build only on a fixable CRITICAL finding, the SBOM does not list the base image's OS packages, and the demo producer image is not scanned. Affects testers: no. Source: [images](deploy/observability.md#images-sbom-and-scan).
- Upgrading a Phase 3 Compose volume is not supported. Affects testers: no. Source: [volumes](deploy/compose.md#volumes-and-credentials).

## Security

- G-1 (Low): the resolved address of a cluster host is not re-checked after DNS resolution and private ranges are not blocked separately; protection rests on the operator's allowlist. There is no DNS-rebinding test. Affects testers: no. Source: [remaining gaps](security/review-2026-12.md#remaining-gaps).
- G-2 (Low): the proxy's log filtering has no automated test. Affects testers: no. Source: [remaining gaps](security/review-2026-12.md#remaining-gaps).
- G-3 (Low): there is no per-workspace request rate limit and no test of the API under load. Affects testers: no. Source: [remaining gaps](security/review-2026-12.md#remaining-gaps).
- G-4 (Medium), partly closed: by default every member, viewers included, can read event payloads. An owner can restrict that by role ([guardrails](control-plane/README.md#workspace-guardrails-adr-0026)); header names stay visible and there are no per-workspace redaction rules (the field list is one setting for the installation). Affects testers: yes. Source: [remaining gaps](security/review-2026-12.md#remaining-gaps).
- G-5 (Medium): there is no Gradle dependency verification or lockfile and no CodeQL. Affects testers: no. Source: [remaining gaps](security/review-2026-12.md#remaining-gaps).
- Masking of personal data is best effort: it finds field names holding words such as `email` or `phone`, and email addresses, phone numbers and card numbers inside text. Names, postal addresses in a sentence, phone numbers without `+`, the North American shape or a leading `0`, and header names are shown. It can also hide something harmless (`tokenCount`, a digit group shaped like a phone number). Affects testers: yes. Source: [redaction](control-plane/README.md#redaction-threats-t-9-and-t-35).
- A changed email address is not verified, because StreamCore sends no mail. Affects testers: yes. Source: [accounts](control-plane/README.md#account-and-workspace-changes).
- A deleted workspace cannot be restored, and its audit entries stay in the database with no page or API to read them. Affects testers: yes. Source: [ADR-0033](adr/0033-workspace-deletion.md).
- StreamCore creates topics but cannot delete them, and the topic creation rate limit is counted per instance. Affects testers: yes. Source: [ADR-0032](adr/0032-topic-creation.md).
- A stalled partition whose owner is busy on other partitions and reading more than is produced there is reported as lag, not as stalled, until the owner catches up. Affects testers: yes. Source: [diagnostics](diagnostics/README.md).
- Redaction by field name applies only to JSON objects, arrays and headers. A password in plain text or malformed JSON is shown, and so is content of Avro, Protobuf or other encodings unless the value patterns find something. Affects testers: yes. Source: [redaction](control-plane/README.md#redaction-threats-t-9-and-t-35).
- Removing the newest rows of an audit chain is not detectable without an external anchor. Affects testers: no. Source: [authentication and audit](control-plane/README.md#authentication-roles-and-tenancy-milestone-41).
- The local `docker-compose.yml` ships a public example encryption key; anyone with the repository can decrypt a database encrypted with it. Affects testers: yes. Source: [keyring](deploy/compose.md#the-keyring).
- The metrics and health port (9091) and Prometheus have no authentication and must not be exposed. Affects testers: yes. Source: [never expose 9091](deploy/observability.md#security-never-expose-port-9091).
- The secret masking filter does not rewrite exception stack traces. Affects testers: no. Source: [logs](deploy/observability.md#logs).
- The diagnostics model was not run against a real model in the security review. Affects testers: no. Source: [review](security/review-2026-12.md).
- The dynamic scan does not cover session-only operations, attaches no Kafka broker and does not scan the observability profile. Affects testers: no. Source: [scope limits](security/scan-results.md#scope-limits).
- The dynamic scan accepts some Low and Informational findings; no High or Medium finding appeared. Affects testers: no. Source: [accepted findings](security/scan-results.md#accepted-findings).
- The public demo trusts the third-party DNS service `sslip.io` for its name, has no backups and runs one Kafka broker. Affects testers: no. Source: [ADR-0036](adr/0036-public-demo-on-aws.md), T-37.
- The AWS controls (open ports, IAM, instance metadata) are checked statically only, and budget alert delivery is not verified. Affects testers: no. Source: [AWS threats](security/threat-model.md#aws-environment-m93).
- Egress from the AWS host is open and OS patching is the operator's job. A host-network container or host process can still get instance role credentials. Affects testers: no. Source: [AWS threats](security/threat-model.md#aws-environment-m93).
- A compromised host OS, malicious operators of a self-hosted install and side-channel attacks are out of scope. Affects testers: no. Source: [out of scope](security/threat-model.md#out-of-scope-for-now).
- The security report acknowledgement time (7 days) is a goal, not a guarantee. Affects testers: no. Source: [security policy](../SECURITY.md#reporting-a-vulnerability).

## Measurements not yet made

- The time for a new user to go from `git clone` to topics and consumer lag has not been measured with external testers. There are no reports yet. Affects testers: yes. Source: [tester results](testers/results.md).
- All published benchmark numbers come from virtual machines in a development sandbox, not from production or real hardware. Affects testers: no. Source: [environments](benchmarks/results.md#environments).
- Not measured: fetch and mixed workloads of the load generator (and its end-to-end fetch workload after the read-path change), cold reads, concurrent-reader throughput, and `ReadBench` at index intervals 1024 and 65536 after the change. Affects testers: no. Source: [never measured](benchmarks/results.md#never-measured).
- Not measured: more than one partition or topic under load, or record sizes other than 1 KiB in the load generator. Affects testers: no. Source: [never measured](benchmarks/results.md#never-measured).
- Throughput and latency of the replicated engine were not measured; the fault soak is not a benchmark. Affects testers: no. Source: [never measured](benchmarks/results.md#never-measured).
- Latency and load of the control plane, its API and the console were not measured. Affects testers: yes. Source: [never measured](benchmarks/results.md#never-measured).
- Nothing was measured on real hardware or a cloud instance, including whether a `t4g.small` has enough memory for the production stack (the [public demo](runbooks/public-demo.md#sizing) was sized from a local amd64 measurement). Affects testers: no. Source: [never measured](benchmarks/results.md#never-measured), [AWS](../deploy/terraform/aws/README.md#install-the-stack).
- There is no comparison with Kafka or any other system. Affects testers: no. Source: [never measured](benchmarks/results.md#never-measured).
- async-profiler was not run (the sandbox kernel blocks perf events), fsync-policy load runs were not done, and the cause of a pause of about 40 ms seen in every load run is not known. Affects testers: no. Source: [roadmap, Phase 6](plan/roadmap.md#phase-6-benchmarks-profiling-measured-optimisation-).

## Out of scope for v0.1

- The LLM assistant. (A later phase added an optional diagnostics model that is off by default.) Affects testers: no. Source: [PRD](product/PRD.md#v01-scope-phases-05-plus-rule-based-diagnostics), [roadmap, Phase 8](plan/roadmap.md#phase-8-diagnostics-).
- Replication. (A later phase added it to the experimental engine only.) Affects testers: no. Source: [PRD](product/PRD.md#v01-scope-phases-05-plus-rule-based-diagnostics), [roadmap, Phase 7](plan/roadmap.md#phase-7-experimental-replication-).
- A hosted multi-tenant connection to private clusters. Affects testers: no. Source: [PRD](product/PRD.md#v01-scope-phases-05-plus-rule-based-diagnostics).
- An SDK beyond a CLI. (A later phase added a Java client, built from source.) Affects testers: no. Source: [PRD](product/PRD.md#v01-scope-phases-05-plus-rule-based-diagnostics), [Java client](cli/README.md#java-client).
- Kubernetes and multi-region. Affects testers: no. Source: [PRD](product/PRD.md#v01-scope-phases-05-plus-rule-based-diagnostics).
- Enterprise SSO: OpenID Connect and SCIM 2.0 provisioning are supported ([single sign-on](auth/sso.md), [SCIM](auth/scim.md)); SAML is not. SCIM is untested against a real identity provider, and accounts SCIM creates cannot sign in with a provider that sends no `email_verified` (Entra ID). SCIM has no bulk, sorting or ETags. A TOTP [second factor](auth/mfa.md) protects password sign-in, with optional passkeys as a second factor only (never instead of the password); they are tested with a software authenticator, not with a real device. There is no administrator reset for a user who has lost both the authenticator and the recovery codes. Affects testers: no. Source: [PRD](product/PRD.md#v01-scope-phases-05-plus-rule-based-diagnostics).
- Replacing Kafka, or claiming production readiness or Kafka compatibility for the experimental engine, is a non-goal. Affects testers: no. Source: [non-goals](product/PRD.md#non-goals).
- StreamCore is not a general observability platform; it exports to Prometheus, Grafana and OpenTelemetry. Affects testers: no. Source: [non-goals](product/PRD.md#non-goals).
