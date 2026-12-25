# Threat model (initial)

Method: STRIDE over the planned architecture. Updated whenever a phase adds a trust boundary. Status: **design**. Mitigations are requirements for the phase that introduces the component.

Which of them are implemented and verified, with the remaining gaps: [security review, December 2026](review-2026-12.md). The dynamic scan of the production stack: [scan results](scan-results.md).

## Assets
Kafka cluster credentials · event payloads (may contain personal data) · API keys · user accounts and sessions · audit log integrity · availability of the user's Kafka cluster (StreamCore must never overload it).

## Trust boundaries
1. Browser ↔ control plane (internet)
2. CLI or SDK ↔ control plane (API keys)
3. Control plane ↔ user Kafka cluster (credentials, untrusted payload data)
4. Control plane ↔ LLM provider (third party)
5. Engine network port ↔ any client (untrusted bytes)
6. Workspace ↔ workspace (tenant isolation inside one deployment)

## Threats and mitigations

| ID | Threat | Mitigation | Verified by |
|---|---|---|---|
| T-1 | Broken tenant isolation: workspace A reads B's clusters or events | Every query is scoped by `workspace_id` from the authenticated principal, never from request input; PostgreSQL row-level security as a second layer | `TenantIsolationTest` (every workspace operation against another tenant, plus raw-SQL RLS checks as `streamcore_app`) |
| T-2 | **SSRF**: a user registers a "cluster" at an internal address (a cloud metadata service, internal services) | Self-hosted v1: an allowlist configured by the operator. Hosted: no user-supplied addresses at all; private clusters connect through an outbound connector agent (ADR-0007). Block link-local, loopback and RFC1918 ranges unless allowlisted; re-check after DNS resolution | Unit tests on the address validator (`BootstrapServersTest`); allowlist tests through the API (`ClusterApiTest.hostsOutsideTheAllowlistAre422`, `ClusterSeederTest`). DNS-rebinding test: not yet written (no re-check after DNS resolution yet) |
| T-3 | Credential exposure in the database, logs or AI prompts | Envelope encryption (AES-GCM, key outside the database); credentials never returned by the API (write-only); log redaction filter; diagnostics get no credentials | `CredentialCipherTest` (round trip, tamper detection on every envelope field, row binding, rotation); `ClusterCredentialsTest` (a real SASL/SCRAM broker: no API response, database row, audit event or captured log line holds the password); `SecretMaskingFilterTest`; `CredentialValidatorTest` (messages never echo a PEM or password); `CryptoStartupTest` (startup refusal, re-wrap). Telemetry (ADR-0024): metric tags come from fixed sets and the scrape holds no names, emails, ids or keys (`StreamcoreMetricsTest`, `ObservabilityTest.domainMetricsAreCountedAndTheScrapeHoldsNoNamesOrSecrets`); exported spans keep an allowlist of attributes, so no request path, exception message or token (`ObservabilityTest.aRequestIsExportedAsASpanWhoseTraceIdIsInTheLogLine`); no password, session id or key in JSON logs or spans (`ObservabilityTest.noCredentialSessionIdOrKeyReachesTheLogOrASpan`); the actuator is not served on the application port (`ObservabilityTest.theActuatorIsOnTheManagementPortOnly`). Production stack (M9.2): secrets come from files, never `.env` or images (`FileSecretsEnvironmentTest`); the production profile refuses the development key, the public example key, a missing keyring and default or short database passwords (`ProductionGuardTest`, `ProductionStartTest`); proxy access logs drop headers, query strings and invitation tokens (checked by hand locally, no automated test) |
| T-4 | API key leakage | Show the key once; store a SHA-256 hash with a lookup prefix (`sc_live_ab12…`); scoped and expiring keys; rotation; audited use | `ApiKeyTest` (no plaintext in the database, shown once, expired/revoked/unknown keys get one 401, no cookie fallback) |
| T-5 | SQL injection | Parameterised queries only (Spring Data or jOOQ); no string-built SQL | `SqlRuleTest` (fails on string-built SQL in main sources) |
| T-6 | XSS through event payloads shown in the UI | Payloads rendered as text only (React escaping), never as HTML; content-type sniffing off; a strict Content Security Policy | Playwright test with a script payload |
| T-7 | CSRF | Same-site cookies, CSRF tokens for cookie sessions; API keys only in headers | `AuthTest` CSRF tests (cookie mutations need the CSRF header; bearer calls are exempt) |
| T-8 | Unbounded resource use (DoS on StreamCore or on the user's Kafka) | Limits on page size, payload preview, fetch bytes, concurrent replays, experiment duration and events; quotas per workspace; consumer fetch limits | Load tests in Phase 6 |
| T-9 | Sensitive payload exposure to too many people | Role-based payload visibility; field-level redaction rules; previews truncated; payloads never stored in PostgreSQL | Authorization tests |
| T-10 | Unsafe replay triggers real side effects (payments, emails) | Replay defaults to sandbox topics; a production target needs the admin role, a typed confirmation, a dry-run preview and creates an audit entry; replayed records carry a `streamcore-replay` header | Tests: `ReplayApiTest` (operator refused on a production target; admin without or with a wrong `confirmTopic` refused; sandbox default; dry run writes nothing; expiry; audit), `ReplayExecutionTest` (exact records, replay headers, rate limit, cancel, resume after a crash), `ReadOnlyTest`, `WriteBoundaryTest` (only the replay package has a producer) |
| T-11 | Malicious bytes on the engine port | Length-prefixed frames with a maximum size, timeouts, connection limits, strict parsing; fuzzing | Protocol fuzz tests (Phase 2) |
| T-12 | Prompt injection through event payloads, logs or topic names fed to the LLM | The LLM gets structured metrics, not raw payloads; read-only allowlisted tools; outputs are never executed; untrusted text is fenced and labelled; no automatic mutations | Seeded injection cases in the AI evaluation set. The fencing, allowlisted tools and evidence validation are implemented ([diagnostics](../diagnostics/README.md#optional-model), M8.2) |
| T-13 | Audit log tampering | Append-only table; the application role cannot update or delete it; hash-chained entries | `AuditTest` (app role cannot update or delete; triggers reject changes; chain verification finds the first broken row) |
| T-14 | Supply chain: malicious dependency | Pinned versions, lockfiles, Dependabot, `gradle dependency verification` metadata, CodeQL | CI |

### AWS environment (M9.3)

[deploy/terraform/aws](../../deploy/terraform/aws/README.md) adds a boundary: internet ↔ the single host, and host ↔ AWS APIs. It has not been applied in a real account. "Static scan" below means `scripts/terraform-check.sh` (Terraform validate and checkov), which checks the configuration, not a running account.

| ID | Threat | Mitigation | Verified by |
|---|---|---|---|
| T-15 | Attack on the public host (open ports, stolen or guessed SSH access) | Security group opens only TCP 80 and 443; no key pair and no SSH, operators use SSM Session Manager; default security group emptied; encrypted root volume. Egress is open, and OS patching is the operator's job | Static scan. Ports and session access not verified on a live host |
| T-16 | A compromised host or operator path reaches other AWS data, or destroys the backups | Instance role: SSM managed policy, list one bucket, put and get under one prefix, no delete; own Parameter Store values denied (the managed policy would allow them). Bucket private, versioned, TLS only. The host can still overwrite a backup; the older version is kept only for `backup_noncurrent_days` | Static scan and review of `iam.tf`. IAM behaviour not verified in AWS |
| T-17 | Instance role credentials stolen through SSRF or a compromised container (see T-2) | IMDSv2 required with a hop limit of 1, so bridge-network containers cannot get a token. A host-network container or a host process still can | Static scan (`http_tokens`). Not verified on a live host |
| T-18 | Unexpected cost: traffic flood, CPU credit surcharge, or abused account credentials | AWS Budgets email at 80% actual and 100% forecast. Alerts only, with a delay; nothing is stopped. No rate limiting or DDoS protection is added in front of the host | Variable validation (positive limit, at least one address). Alert delivery not verified |

### Production stack (M9.2)

| # | Threat | Mitigation | Test |
|---|---|---|---|
| T-19 | Backups read, or useless when needed (stolen bucket or host; a restore that fails) | `age` encryption to a public key whose private half is kept off the host; the keyring is not in the backup; the host role cannot delete objects; documented restore that refuses a non-empty database | `RestoreDrillTest` (restore into an empty database: migrations, row counts, audit chain, credential decrypts with the keyring and not without; no plaintext credential in the dump). Encryption and scripts exercised locally, S3 not |
| T-20 | Spoofed client address or cookie sent in clear behind the proxy | Caddy replaces `X-Forwarded-*`; forwarded headers trusted only from its address; HSTS; cookies `Secure` | `ProductionStartTest` (spoofed `X-Forwarded-For` ignored from another address, used from the proxy; `Secure` cookie); `ProductionGuardTest` |
| T-21 | A stranger reaches a new installation first and becomes its owner | One-time setup token for the first account, readable only on the host, compared in constant time, wrong guesses rate limited per address, ignored once any account exists; production refuses to start without one of at least 32 characters, in either registration mode | `SetupTokenTest` (403 without or with a wrong token, 201 and owner with it, no effect afterwards, 429, status flips); `ProductionGuardTest`; console test in `auth.test.tsx` |
| T-22 | A personal access token is stolen or misused (shell history, a committed file, logs), or used to widen its own access or to run a production replay unattended | 256-bit random tokens with a scannable `sct_` prefix, only the SHA-256 stored, shown once; one workspace, role capped by the current membership on every request; required expiry, revocation, revoked on member removal; refused for account, token, key, invite and member operations, for approving a production replay and for the sandbox flag; session cookie plus token is refused; bad credentials rate limited per address; audited at creation, first use and revocation; masked in logs; the CLI never takes a token as an argument and redacts it in verbose output | `AccessTokenTest`: `createReturnsTheTokenOnceAndNothingElseEverShowsIt`, `aDemotedUsersTokenIsCappedAtTheNewRole`, `aRemovedMembersTokenIsRefusedAndStaysRevokedAfterRejoining`, `anotherWorkspaceIsForbiddenAndTheWorkspaceListShowsOnlyItsOwn`, `expiredRevokedMalformedAndUnknownTokensGetTheSame401`, `repeatedBadBearerCredentialsFromOneAddressGet429`, `tokensCannotUseAccountTokenKeyOrMembershipEndpoints`, `aTokenCannotMakeAProductionClusterLookLikeASandbox`, `aTokenMayPlanAProductionReplayButNeverApproveIt`, `creationFirstUseAndRevocationAreAuditedWithoutTheSecretOrHash`; `SecretMaskingFilterTest.masksAWholeAccessTokenButKeepsItsDisplayPrefix`; `CliTest.aTokenArgumentIsRefusedWithoutEchoingIt`, `CliTest.verboseOutputAndErrorsNeverShowTheToken` |

## Out of scope (for now)
A compromised host OS, malicious operators of a self-hosted install, and side-channel attacks.
