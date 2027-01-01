# StreamCore control plane

The control plane is a Spring Boot service (Java 21, Spring Boot 4.2) that lets you register Kafka clusters and look at
them: topics and partitions, events, consumer groups with lag, and a live lag and throughput stream. It is Phase 3 of the
roadmap, extended in Phase 4.1 with accounts, workspaces, roles, API keys and an audit log. The API contract is [`docs/api/openapi.yaml`](../api/openapi.yaml); the design is
[ADR-0014](../adr/0014-control-plane-read-only-kafka-inspection.md).

PostgreSQL stores accounts, workspaces, clusters, sessions and the audit log (metadata, never event payloads). Everything else is read from Kafka on
demand.

## Authentication, roles and tenancy (milestone 4.1)

Design: ADR-0016 (identity, sessions, keys, roles) and ADR-0018 (tenant isolation, audit log). Every `/api/v1` call except
register, login and the invite preview needs a caller: a session, an API key or a
[personal access token](#personal-access-tokens).

- **Sessions.** `POST /api/v1/auth/login` sets the `SC_SESSION` cookie (HttpOnly, SameSite=Lax, `Secure` by default, no
  max-age). Sessions are stored in PostgreSQL (Spring Session JDBC): idle timeout 12 h, absolute timeout 7 days. Cookie
  mutations need the `X-XSRF-TOKEN` header, copied from the readable `XSRF-TOKEN` cookie.
- **Single sign-on.** OpenID Connect providers from `streamcore.auth.oidc.*` start the same session as a password login;
  identities are matched by issuer and subject. A workspace can require it (`requireSso`), with an audited password
  fallback for owners; tokens and API keys are unaffected. Setup and rules: [single sign-on](../auth/sso.md).
- **Second factor.** A user with TOTP on finishes a password login with a code or a recovery code; a workspace can
  require a second factor (`requireMfa`), with the same owner fallback. Rules: [second factor](../auth/mfa.md).
- **SCIM.** `/scim/v2` lets an identity provider manage a workspace's members with a per-workspace `scim_` token, which
  is valid nowhere else. Setup and rules: [SCIM](../auth/scim.md).
- **API keys.** `Authorization: Bearer sc_<id>_<secret>`. Keys belong to one workspace, carry a role up to admin, may
  expire, and are shown once; only a SHA-256 hash of the secret is stored. A key never falls back to the cookie and needs
  no CSRF token. Session-only operations answer 403 to a key: the account operations (logout, password, creating a
  workspace, accepting an invite), changing or removing a member, listing, creating or revoking invites, listing, creating
  or revoking API keys, creating, changing or deleting webhooks, and everything about personal access tokens (`getMe` answers 401, as the contract says). A key may list members. Removing a member revokes the keys they created.
- **Roles.** `viewer` < `operator` < `admin` < `owner`. In this milestone: viewer reads clusters, topics, events, groups
  and streams; admin creates, changes, deletes and tests clusters, manages invites, keys and members; owner may also
  promote to or remove owners. The per-operation minimum is in `docs/api/openapi.yaml`. A non-member (or a key of another
  workspace) gets 404, so a workspace slug does not reveal that it exists; a member below the minimum gets 403.
- **Passwords.** Argon2id; 12 to 128 characters; rejected if on the bundled list of the 10,000 most common passwords, a listed word with digits or symbols around it, a repeated unit or a plain run
  (compared case-insensitively). An unknown email costs the same time as a wrong password. Changing the password with a
  wrong current password is a 400 on field `currentPassword` (not 401) and counts toward the rate limit.
- **Rate limit.** Per lower-cased email and per client IP. A password check first reserves an attempt slot, so failures plus checks still running never exceed 5 (parallel guesses get 429 instead of all being verified). Registration shares the limiter under its own per-IP key: refused registrations (closed, bad invite, taken email) count as failures, and closed registration is refused before the password is hashed. 5 failures, then a backoff of 2^(n-5) seconds up to 15 minutes
  (429 with `Retry-After`). The window lapses 15 minutes after the last failure; a success clears the email counter. The
  counters are in PostgreSQL (`login_attempts`; emails and addresses stored as SHA-256), so all instances share them and
  a restart keeps them. A slot that is never given back (the instance died) lapses after a minute. Once a minute each
  instance deletes rows that can no longer refuse anything and trims the table to `max-keys`, least recently used first,
  so between prunes it can briefly exceed that. The client IP is the socket address; behind a reverse proxy
  set `server.forward-headers-strategy` deliberately, and do not trust `X-Forwarded-For` otherwise. An attacker can lock
  a known email out for up to 15 minutes.
- **Registration.** `first-user-only` (default): the first account becomes owner of every workspace, later registrations
  get 403 and join through invites. `open` allows anyone to register.
- **Database isolation.** Flyway runs as `streamcore_owner`; the service runs as `streamcore_app`, which cannot create or
  alter objects. Row-level security (enabled and forced) on `clusters` and `audit_events` scopes rows to the workspace
  set at the start of each transaction. Details in
  [`data-model-and-api.md`](../architecture/data-model-and-api.md).
- **Audit log.** Every state change and every login, failed login and logout is an append-only row in a hash chain per
  workspace (plus a `global` chain for account events). `GET /api/v1/workspaces/{ws}/audit-events` lists it and
  `POST /api/v1/workspaces/{ws}/audit-events/verification` recomputes the chain and reports `firstBrokenId`. In production a
  nightly job also checks every chain against earlier anchors kept in a locked S3 bucket (`docs/runbooks/audit-chain.md`). Details never hold passwords, keys or credentials. A
  trigger rejects UPDATE, DELETE and TRUNCATE. Truncating the tail of a chain (removing the newest rows) is not detectable
  without an external anchor. `?action=` matches an action and everything below it (`replay` finds `replay.*`), and each event carries a `targetLabel`, the target's current name in that workspace (ADR-0035).

### Database roles

`deploy/postgres/init/01-roles.sh` creates the roles on first start of the Compose Postgres (needs
`STREAMCORE_DB_OWNER_PASSWORD` and `STREAMCORE_DB_APP_PASSWORD`). For your own Postgres, as a superuser, in the database:

```sql
create role streamcore_owner login password '...' nosuperuser noinherit;
create role streamcore_app login password '...' nosuperuser noinherit;
alter database streamcore owner to streamcore_owner;
revoke all on database streamcore from public;
grant connect on database streamcore to streamcore_owner, streamcore_app;
revoke create on schema public from public;
grant usage on schema public to streamcore_app;
grant all on schema public to streamcore_owner;
```

A Phase 3 Compose volume has no such roles: run `docker compose down -v` (loses the registered clusters) or run the SQL
above.

## Personal access tokens

A token lets the [`streamcore` CLI](../cli/README.md) and your own scripts act as you in one workspace (ADR-0024,
threat T-22). Create and revoke tokens in the console, on the Account page, or with the session-only API:
`POST`, `GET` and `DELETE /api/v1/workspaces/{ws}/tokens` (`GET ?scope=all` lists everyone's, for admins).

- **Format.** `sct_` followed by 32 random bytes in base64url (43 characters). Secret scanners can match
  `sct_[A-Za-z0-9_-]{43}`. The list shows the first 8 characters after `sct_`.
- **Storage.** Only the SHA-256 of the whole token. A fast hash is enough because the token has 256 random bits;
  slow password hashes protect guessable secrets. The token is shown once, in the answer to the create request.
- **Role.** viewer, operator or admin, never owner, and never above your own when you create it. Each request gets the
  lower of the token's role and your membership role at that moment. Removing you from the workspace revokes your
  tokens there; they stay revoked if you rejoin.
- **Expiry.** Required: 1 to 365 days, default 30. Changing your password revokes
  all your tokens (below).
- **Requests.** `Authorization: Bearer sct_...`. No session, no cookie, no CSRF token. Sending the session cookie as
  well is a 400. An unknown, expired or revoked token is a 401 with one message for all cases. Another workspace is
  a 403. Failed bearer credentials count against the client address and then answer 429.
- **Refused to tokens (403).** Everything under `/api/v1/auth` and `/api/v1/me`, creating a workspace, accepting or
  creating, listing or revoking invites, changing or removing members, creating tokens, listing, creating or revoking API keys, approving a production
  replay, and setting a cluster's sandbox flag or changing the connection of a sandbox cluster. Each of these could
  mint more access or get around the human confirmation of a production replay.
- **Replays.** A token with the operator role may plan any replay (planning is a dry run) and approve a sandbox replay.
  It can never approve a production replay; an admin does that in the console by typing the topic name. Offset resets
  follow the same rule. Reject and
  cancel work as for any caller. Workspace API keys follow the same rule: no API key can approve a production
  replay, whatever its role.
- **Password change.** Changing your password revokes all your tokens in every workspace, in the same transaction, and
  ends your other sessions (the current one stays signed in). Each affected workspace gets one `access_token.revoked`
  audit event with reason `password_changed` and the token prefixes. Workspace API keys belong to the workspace, not to
  you, and are not touched: revoke them separately if they may have leaked.
- **Audit.** `access_token.created`, `access_token.first_used` and `access_token.revoked`. Actions taken with a token
  have actor type `access_token`. Neither the token nor its hash is logged. `lastUsedAt` is written at most once a
  minute per token.

If a token leaks, see the [leaked token runbook](../runbooks/leaked-token.md).

## Agent access (MCP)

`POST /mcp` is a read-only MCP endpoint for AI assistants. It takes personal access tokens only. See
[docs/mcp](../mcp/README.md).

## Run locally

```sh
docker run -d --name streamcore-pg -p 127.0.0.1:5432:5432 \
  -e POSTGRES_DB=streamcore -e POSTGRES_USER=streamcore -e POSTGRES_PASSWORD=streamcore postgres:17-alpine
./gradlew :control-plane:bootRun
curl http://127.0.0.1:8080/health/ready   # {"status":"UP","version":"0.1.0-SNAPSHOT"}
```

Create the roles first (see above; the quick start below uses the bootstrap user for everything, which works only if you
also set `STREAMCORE_DB_OWNER_USER`/`PASSWORD` and `STREAMCORE_DB_USER`/`PASSWORD` to roles that exist). Then register
the first account (`POST /api/v1/auth/register`); it owns workspace `local`. Cluster calls need its session cookie or an
API key.

Register a cluster with an API key (the host must be on the allowlist, see below):

```sh
curl -X POST http://127.0.0.1:8080/api/v1/workspaces/local/clusters -H "Authorization: Bearer $KEY" \
  -H 'Content-Type: application/json' -d '{"name":"dev","bootstrapServers":"localhost:9092"}'
```

Flyway creates the schema on start.

The web console is bundled only when you ask for it: `./gradlew :control-plane:bootJar -PconsoleDist=<dir>` (after
`npm run build` in `console/`) copies `<dir>` into the jar under `static/`. This is what `control-plane/Dockerfile` does.
Without `-PconsoleDist` the jar and `bootRun` contain no console and `GET /` returns a 404 problem response; the API and
health endpoints work either way. (The test sources carry their own placeholder `static/index.html` for the SPA-fallback
tests; it never ships in a jar.)

## Configuration

Spring Boot's usual relaxed binding applies: `streamcore.events.preview-bytes` can be set as the environment variable
`STREAMCORE_EVENTS_PREVIEWBYTES` or as a command-line argument.

| Key / environment variable | Default | Meaning |
| --- | --- | --- |
| `server.address` / `SERVER_ADDRESS` | `127.0.0.1` | Listen address. Loopback only by default. |
| `server.port` / `SERVER_PORT` | `8080` | Listen port. |
| `management.server.port` / `STREAMCORE_MANAGEMENT_PORT` | `9091` | Actuator port (`/actuator/health`, `/actuator/info`, `/actuator/prometheus`), without authentication. Must differ from `server.port`. Never expose it publicly. See [observability](../deploy/observability.md). |
| `management.server.address` / `STREAMCORE_MANAGEMENT_ADDRESS` | `SERVER_ADDRESS` | Actuator listen address. |
| `STREAMCORE_OTLP_ENDPOINT` | unset | Full OTLP/HTTP traces URL, for example `http://otel-collector:4318/v1/traces`. Spans are exported only when set. |
| `management.tracing.sampling.probability` / `STREAMCORE_TRACE_SAMPLING` | `1.0` | Share of requests that are sampled (0.0 to 1.0). |
| `STREAMCORE_LOG_FORMAT` | unset (text) | `json` or `ecs` for Elastic Common Schema JSON, `logstash` for Logstash JSON, `text` for the readable default. Trace and span ids are included in all of them. The committed `docker-compose.yml` sets `json`. |
| `spring.datasource.url` / `STREAMCORE_DB_URL` | `jdbc:postgresql://localhost:5432/streamcore` | PostgreSQL JDBC URL. |
| `spring.datasource.username` / `STREAMCORE_DB_USER` | `streamcore_app` | Runtime database role (development default). Also the role Flyway grants table rights to. |
| `spring.datasource.password` / `STREAMCORE_DB_PASSWORD` | `streamcore_app` | Runtime role password (development default). |
| `spring.flyway.url` / `STREAMCORE_DB_OWNER_URL` | the datasource URL | JDBC URL for migrations. |
| `spring.flyway.user` / `STREAMCORE_DB_OWNER_USER` | `streamcore_owner` | Migration role (owns the schema). |
| `spring.flyway.password` / `STREAMCORE_DB_OWNER_PASSWORD` | `streamcore_owner` | Migration role password. |
| `streamcore.auth.oidc.providers` | empty | Single sign-on providers ([single sign-on](../auth/sso.md)). |
| `streamcore.auth.oidc.allow-insecure-issuer` | `false` | Allows an `http` issuer, for development only. |
| `streamcore.scim.requests-per-minute` | `600` | SCIM requests per token per minute, per instance ([SCIM](../auth/scim.md)). |
| `streamcore.auth.registration` / `STREAMCORE_AUTH_REGISTRATION` | `first-user-only` | `first-user-only` or `open`. |
| `streamcore.auth.secure-cookie` / `STREAMCORE_AUTH_SECURE_COOKIE` | `true` | `Secure` flag of the session and CSRF cookies. Browsers send it over plain `http://` only for localhost (not Safari); set `false` only for plain-HTTP development. The committed `docker-compose.yml` sets it to `false` for the loopback-only local stack; every other deployment keeps `true`. |
| `streamcore.auth.passkeys.rp-id` / `STREAMCORE_AUTH_PASSKEYS_RP_ID` | unset | Relying party id (a domain) for [passkeys](../auth/mfa.md#passkeys). Passkeys are off until this and the origins are set. |
| `streamcore.auth.passkeys.origins` / `STREAMCORE_AUTH_PASSKEYS_ORIGINS` | unset | Allowed console origins, comma separated. Never taken from a request. |
| `streamcore.auth.passkeys.rp-name` | `StreamCore` | Name the browser shows. |
| `streamcore.auth.setup-token` / `STREAMCORE_SETUP_TOKEN` (or `STREAMCORE_SETUP_TOKEN_FILE`) | unset | While no account exists, registering needs this value as `setupToken`; afterwards it is ignored. `GET /api/v1/auth/setup` says whether it is needed. Required (32+ characters) in production with `first-user-only`. |
| `streamcore.auth.session.idle-timeout` / `.absolute-timeout` | `12h` / `7d` | Session lifetimes. |
| `streamcore.auth.rate-limit.max-failures` / `.window` / `.max-backoff` / `.max-keys` | `5` / `15m` / `15m` / `10000` | Login rate limiter. |
| `streamcore.clusters.allowed-hosts` / `STREAMCORE_ALLOWED_HOSTS` | `localhost,127.0.0.1,kafka` | Hosts a cluster may use. Exact, case-insensitive match; `*.example.com` allows any subdomain (not `example.com` itself). |
| `streamcore.webhooks.allowed-hosts` / `STREAMCORE_WEBHOOK_ALLOWED_HOSTS` | empty | Hosts a [webhook](../webhooks.md) may use, matched like the cluster list. The two lists are independent. |
| `streamcore.seed-clusters[n].name` and `.bootstrap-servers` / `STREAMCORE_SEEDCLUSTERS_0_NAME`, `STREAMCORE_SEEDCLUSTERS_0_BOOTSTRAPSERVERS` | empty | Clusters registered in workspace `local` at startup if no cluster with that name exists. Each is validated and checked against the allowlist like an API request; an invalid or disallowed one is logged and skipped. Docker Compose seeds `local-compose` → `kafka:9092`. |
| `streamcore.seed-clusters[n].sandbox` / `STREAMCORE_SEEDCLUSTERS_0_SANDBOX` | `false` | Registers the seed as a sandbox cluster (replay and lab target). Compose needs `STREAMCORE_SEEDCLUSTERS_0_SANDBOX: "true"` for `local-compose`. An existing cluster is never changed by seeding. |
| `streamcore.replay.worker-enabled` / `.workers` / `.poll-interval` | `true` / `2` / `1s` | The replay worker: pool size and how often it looks for approved jobs. |
| `streamcore.replay.lease` / `.renew-every` / `.cancel-poll` | `30s` / `10s` / `1s` | Database lease of a running job, how often it is renewed, how often a running job reads the cancel flag. |
| `streamcore.replay.checkpoint-records` / `.checkpoint-interval` | `1000` / `5s` | Progress is saved (after a producer flush) at whichever comes first. |
| `streamcore.replay.plan-deadline` / `.plan-max-scanned` | `60s` / `5000000` | Limits of a dry run: time, and source records read. |
| `streamcore.replay.sweep-interval` / `.approval-window` | `1m` / `24h` | How often overdue plans are marked expired; how long a plan can wait for approval. |
| `streamcore.lab.max-concurrent-runs` | `1` | Lab runs at the same time in the whole control plane (also the size of the lab's thread pool). A start beyond it answers 409. |
| `streamcore.lab.toxiproxy-url` | unset | The Toxiproxy API (for example `http://toxiproxy:8474`). Unset, or not answering, `dependency_failure` is refused with 422. |
| `streamcore.lab.toxiproxy-listen-port` / `.toxiproxy-client-host` / `.toxiproxy-client-port` / `.toxiproxy-upstream-host` | `8666` / `127.0.0.1` / `0` (= the listen port) / `host.docker.internal` | Port the proxy listens on inside Toxiproxy; where the sample consumer reaches it; where Toxiproxy reaches the lab's pricing service. |
| `streamcore.lab.effects-jdbc-url` / `.effects-jdbc-user` / `.effects-jdbc-password` | unset | A separate PostgreSQL for the effects tables. Unset, the control plane's own database is used (see below). Env: `STREAMCORE_LAB_EFFECTS_JDBC_URL` and so on. |
| `streamcore.keyring` / `STREAMCORE_KEYRING` | unset | Key-encryption keys, `id:base64key[,id:base64key...]`, first = primary. Exactly one of this and `STREAMCORE_KEYRING_FILE`. See "Cluster credentials". |
| `streamcore.keyring-file` / `STREAMCORE_KEYRING_FILE` | unset | A file with one `id:base64key` per line (`#` comments). |
| `STREAMCORE_DB_PASSWORD_FILE`, `STREAMCORE_DB_OWNER_PASSWORD_FILE` (also `SPRING_DATASOURCE_PASSWORD_FILE`, `SPRING_FLYWAY_PASSWORD_FILE`) | unset | A file holding the password (contents trimmed). Only these names; setting one together with the plain variable is an error. |
| `streamcore.profile` or Spring profile `production` | unset | Refuses to start with unsafe settings: [production guard](../deploy/production.md#the-production-guard). |
| `server.forward-headers-strategy`, `server.tomcat.remoteip.internal-proxies` | unset | Behind a proxy set `native` and the proxy's address only; it decides the client address in the rate limiter and audit log. |
| `streamcore.crypto.dev-key` | `false` | Generates a random in-memory key with a loud WARN. Local development only; stored credentials become unreadable after a restart (startup then refuses). Never a default; cannot be combined with a keyring. |
| `streamcore.crypto.rewrap` (`--streamcore.crypto.rewrap=true`) | `false` | Admin action: re-wrap every stored data key under the primary key, then exit. |
| `streamcore.events.preview-bytes` | `4096` | Maximum size of a payload preview in UTF-8 bytes (base64: characters). |
| `streamcore.events.scan-deadline-ms` | `5000` | Overall time budget of one event scan. |
| `streamcore.events.redact-fields` | `password, passwd, secret, token, accesstoken, refreshtoken, apikey, authorization, cookie, ssn, creditcard, cardnumber, cvv, pin, privatekey, email, emailaddress, phone, phonenumber, address` | Field names whose JSON values are replaced. Matching ignores case and separators; [further names and value patterns](#redaction-threats-t-9-and-t-35) are redacted whatever this list says. |
| `streamcore.topics.max-partitions` | `100` | Most partitions a topic created through StreamCore may have. |
| `streamcore.topics.creations-per-minute` | `10` | Topics one workspace may create per minute, per instance. |
| `streamcore.kafka.request-timeout-ms` | `5000` | Kafka `request.timeout.ms` for every client. |
| `streamcore.kafka.default-api-timeout-ms` | `8000` | Kafka `default.api.timeout.ms` for every client. It bounds how long an interactive read of an unreachable cluster takes; the console does not retry it. |
| `streamcore.kafka.connection-test-timeout-ms` | `5000` | Timeout of `test-connection`. |
| `streamcore.stream.max-streams` | `16` | Maximum concurrent SSE streams; more get 503. |
| `streamcore.stream.max-streams-per-workspace` | `4` | Maximum concurrent SSE streams per workspace; more get 503. |
| `streamcore.stream.timeout-seconds` | `300` | A stream ends after this long; the client reconnects. |
| `streamcore.stream.keep-alive-seconds` | `15` | Interval of SSE keep-alive comments. |
| `streamcore.diagnostics.retention` | `30d` | A finished diagnostic report older than this is deleted (hourly), unless a replay or offset reset was made from it. Env `STREAMCORE_DIAGNOSTICS_RETENTION`. |
| `streamcore.diagnostics.reports-per-cluster` | `100` | Newest reports kept per cluster; older ones are deleted the same way. |
| `streamcore.diagnostics.window` | `15s` | Time between the two samples of a diagnostic report; above 0, at most 30s ([diagnostics](../diagnostics/README.md)). |
| `streamcore.diagnostics.max-topics` / `.max-groups` | `500` / `200` | Most topics and consumer groups read into a snapshot. |
| `streamcore.diagnostics.thresholds.skew-min-messages` / `.skew-ratio` / `.lag-growth-min` / `.lag-min` / `.skew-min-growth` / `.lag-growth-share-min` / `.lag-slow-growth-min` / `.lag-slow-growth-share-min` / `.lag-backlog-seconds-min` | `1000` / `3.0` / `100` / `1000` / `100` / `0.05` / `30` / `0.2` / `60` | Rule thresholds. |
| `streamcore.diagnostics.model.provider` | `none` | `none` or `anthropic`; `anthropic` needs the environment variable `ANTHROPIC_API_KEY` ([optional model](../diagnostics/README.md#optional-model)). |
| `streamcore.diagnostics.model.model` / `.effort` | `claude-opus-5-6` / `medium` | Model id and effort. |
| `streamcore.diagnostics.model.max-turns` / `.max-tokens` | `8` (at most 16) / `16000` | Most requests per report; output limit per request. |
| `streamcore.diagnostics.model.timeout` / `.max-retries` | `120s` (at most 3m) / `2` | Time per diagnosis; SDK retries (0 to 2). |
| `streamcore.diagnostics.model.fallbacks` / `.base-url` | `true` / unset | Server-side refusal fallbacks; other API address. |
| `streamcore.diagnostics.model.prices.<model>.*` / `.daily-token-budget` | `claude-opus-5-6` only / `0` (off) | USD per million tokens for the cost estimate; tokens per workspace and UTC day ([details](../diagnostics/README.md#daily-token-budget)). |
| `streamcore.mcp.requests-per-minute` | `60` | MCP requests per access token and minute, per instance ([MCP](../mcp/README.md)). |
| `spring.threads.virtual.enabled` | `true` | Request threads are virtual threads. |

## Cluster credentials (milestone 4.2, ADR-0017)

Clusters may use `PLAINTEXT`, `SSL`, `SASL_PLAINTEXT` or `SASL_SSL`. Credentials are sent once in `credentials` and are **write-only**: no response, audit event or log line carries them; responses have only `credentialSummary` (`saslMechanism`, `saslUsername`, `tlsCa`, `tlsClientCert`). Only `PATCH` with `credentials` (replaces everything) or `clearCredentials: true` changes them; both together is a 400.

Validation (all 400 with field errors, never echoing a PEM or password): `SASL_*` requires `credentials.sasl`; `PLAINTEXT` and `SSL` reject sasl; `PLAINTEXT` and `SASL_PLAINTEXT` reject tls; `clientCertPem` and `clientKeyPem` go together; certificates must parse (X.509 PEM), keys must be PKCS#8 PEM (`BEGIN PRIVATE KEY`, or `BEGIN ENCRYPTED PRIVATE KEY` with `clientKeyPassword`; PKCS#1 `BEGIN RSA PRIVATE KEY` is rejected); user name and password must not contain control characters. A `PATCH` that changes `securityProtocol` so that the stored credentials no longer fit is a 400 unless credentials are replaced or cleared in the same request. The client certificate is not checked against the key. Hostname verification (`ssl.endpoint.identification.algorithm=https`) stays at the Kafka client default.

**Storage.** Table `clusters` (migration V3): `credentials_ciphertext bytea`, `credentials_key_id text`, `credential_summary jsonb` (non-secret), all null or all set. The ciphertext is a versioned envelope:

```
[version = 1 (1 byte)]
[kekIdLen (1 byte, unsigned)] [kekId (ASCII, kekIdLen bytes)]
[wrapNonce (12)] [wrappedDek (32 + 16 tag = 48)]
[dataNonce (12)] [ciphertext + GCM tag (16)]
```

The credentials are serialised to JSON and encrypted with AES-256-GCM under a fresh random 256-bit data key (DEK) and a random 96-bit nonce. AAD of the data = `version (1) || workspaceId (16, big-endian UUID) || clusterId (16)`, so a ciphertext copied to another row (or workspace) fails to decrypt. The DEK is wrapped with AES-256-GCM under the primary KEK with its own random nonce; AAD of the wrap = `version || kekId bytes`. DEK arrays are zeroed after use (best effort). Only the JDK is used (`javax.crypto`). The `KeyWrapper` interface is the seam for a future Vault or KMS implementation.

**Keyring.** `STREAMCORE_KEYRING` or `STREAMCORE_KEYRING_FILE` (exactly one): each key is exactly 32 bytes in base64, ids are `[A-Za-z0-9_-]{1,32}` and unique; the first entry is primary. Parsing errors never print key material.

**Startup checks.** The control plane refuses to start when any `clusters.credentials_key_id` is not in the keyring, or when credentials exist and the keyring is empty (this also catches a `dev-key` that differs from the key that wrote the rows). The check runs as the first application runner, before the seeder; the HTTP port may already be open for a moment, but the process exits non-zero.

**Rotation.** Add the new key first, restart, run `--streamcore.crypto.rewrap=true` (re-wraps every DEK under the primary; the data and its nonce are copied byte for byte; exits 0), then remove the old key. Steps: docs/deploy/compose.md, "The keyring".

**Decryption and clients.** Credentials are decrypted only when a Kafka client is created (`ClusterService.connection`, used by the test-connection, topics, events, groups and stream paths) and are built into the client config inside the `kafka` package only (`SecurityConfigs`): `sasl.mechanism` and `sasl.jaas.config` (Plain or Scram login module; `\` and `"` in the user name and password are backslash-escaped), `ssl.truststore.type=PEM` with `ssl.truststore.certificates`, `ssl.keystore.type=PEM` with `ssl.keystore.certificate.chain`, `ssl.keystore.key` and `ssl.key.password`. If a row cannot be decrypted, `test-connection` reports `ok: false` and other calls return 503, without detail beyond "wrong key, a different row or damaged data".

**Log masking.** Credential types print `***` in `toString()`. A Logback `TurboFilter` (`SecretMaskingFilter`) re-logs any message containing `sasl.jaas.config`, `ssl.key.password`, `ssl.keystore.key`, `password=` or a PEM private key with the values masked. The Kafka loggers that print whole client configs (`AdminClientConfig`, `ConsumerConfig`, `AbstractConfig`) are set to WARN so config dumps never appear. A test runs a full SASL inspection flow and scans every captured log line.

**Audit.** `cluster.credentials_changed` (with the summary: mechanism, user name, which PEMs) and `cluster.credentials_cleared`, besides `cluster.created` and `cluster.updated`.

**Not tested.** A live TLS or SASL_SSL broker (TLS config building and PEM validation are unit-tested; `SASL_PLAINTEXT` with SCRAM-SHA-512 runs against a real broker), and the `PLAIN` and `SCRAM-SHA-256` mechanisms against a broker.

## Sandbox clusters, DLQs and replay (milestone 5.1, ADR-0019)

**Sandbox.** `clusters.is_sandbox` (V4, default false) is set with `isSandbox` on create or `PATCH`, admin only (the cluster operations are admin-only); a change is audited as `cluster.sandbox_changed` (`from`, `to`). A replay whose target is a sandbox is a sandbox replay; any other target is a production replay.

**DLQs.** `PUT .../topics/{topic}/settings` (admin) sets `dlq` true, false or null (back to the convention) in table `topic_settings` and never touches Kafka; audit `topic.settings_changed`. `TopicSummary.dlq` is `marked` (dlq true), `no` (dlq false) or, with no mark, `convention` when the name ends in exactly `.dlq`, `-dlq`, `.DLT` or `-dlt` (case-sensitive; `.DLQ` and `-DLT` do not match), else `no`. `GET .../dlqs` lists those topics sorted by name, internal topics excluded. `Event.dlq` is decoded from headers: Spring Kafka `kafka_dlt-exception-message`, `-exception-fqcn`, `-original-topic`, `-original-partition`, `-original-offset`, and plain `x-exception-message`, `x-original-topic`, `x-original-partition`, `x-original-offset` (Spring wins per field). Partition may be a 4-byte big-endian int or UTF-8 digits, offset an 8-byte big-endian long or digits; a value made only of digit characters is read as text. Text is redacted and truncated like other payloads; the field is null when no known header is present.

**Replay lifecycle.** `planned` (dry run done, nothing written) then `approved`, `running`, and `succeeded`, `failed` or `cancelled`; or `rejected` or `expired` (24 h unapproved; also marked by a sweep). Planning (operator): the source range is scanned in cycles of at most 10,000 records, the filter is applied to redacted text exactly like the event browser, and the plan holds count, bytes (key plus value), first and last matching offset and up to 20 redacted samples. 422 when nothing matches, more than `maxRecords` match, the range starts before the earliest retained offset, source equals target, or the range is too large to scan in time; 404 when a cluster is not in the workspace or the target topic does not exist (a replay never creates topics). A repeated `Idempotency-Key` returns the existing job with 200 even if the body differs.

**Approval.** An operator may approve a sandbox replay. A production replay (target not a sandbox, at plan or at approval time) needs an admin and `confirmTopic` equal to the target topic, else 403; with [`requireSecondApprover`](#workspace-guardrails-adr-0026) it also needs someone other than the planner. It is approved only in a signed-in session: an access token or an API key gets 403, whatever its role (ADR-0024). At approval the source range is checked again (start offset at most `fromOffset`, end beyond the planned last offset, topics exist), else 409. Approve, reject and cancel by API keys are attributed to the key's creator. Cancel: an approved job is cancelled at once; a running one gets a cancel flag, read within `cancel-poll`, and stops before its next record (the response still says `running`); records already written stay.

**Execution and delivery.** A worker claims a job with a conditional update inside the job's workspace, takes a lease, and runs it with an idempotent `acks=all` producer using the target cluster's decrypted credentials. Records keep key, headers and timestamp per the options and gain `streamcore-replay-id`, `streamcore-source` (`topic/partition/offset`) and `streamcore-replayed-at` (any such headers already present are replaced). Rate limit: token bucket at `recordsPerSecond` with a burst of a tenth of a second. Progress (`recordsDone`, `lastSourceOffset`) is saved after a flush every 1,000 records or 5 s and at the end. **Delivery is at least once**: after a crash a resumed job restarts at `lastSourceOffset + 1`, so records written after the last checkpoint are written again; de-duplicate by `streamcore-source`. If fewer records than planned are found at the end (the source changed), the job is `failed`. Approval records the target cluster's sandbox flag and bootstrap servers; the worker compares them before it runs or resumes the job and fails the job (nothing written) if either changed. Jobs approved before V6 are not checked. Only one job runs per target cluster (an advisory lock serialises claims); others wait as `approved`. Stopping the control plane leaves running jobs running; they resume after the lease expires. A broker may auto-create a topic on a producer's metadata request; the worker checks the target topic first, so a topic deleted after that check could still be re-created by the broker (not tested).

**Worker visibility.** `replay_jobs` is under row-level security by workspace. To find work across workspaces the worker sets the transaction-local `streamcore.replay_worker = 'on'`, which a second policy turns into SELECT-only access (as the audit log does for its global chain). It learns job id and workspace, then claims and runs inside that workspace's scope, so every write is under the workspace policy. Chosen over a SECURITY DEFINER function because it needs no function ownership or BYPASSRLS and mirrors an existing mechanism. Tests: a normal request cannot see another workspace's job (404), no setting shows no rows, and the worker setting shows rows but cannot update them.

**Audit.** `replay.planned`, `.approved`, `.rejected`, `.started`, `.resumed`, `.cancel_requested`, `.cancelled`, `.succeeded`, `.failed`, `.expired`, with source, target, counts and the requester and approver (never payloads).

A replay a person planned from a diagnosis model's proposal ([diagnostics](../diagnostics/README.md#proposed-replays))
has `proposedByModel: true` and `proposalReportId`, in the API and the `replay.*` audit events; the console says
"Proposed by the model (unverified)" on its page. The rules above are the same for it, and one more: into a cluster that
is not a sandbox it can be approved only while the workspace requires a second approver (`409` otherwise).

## Consumer group offset resets (ADR-0038)

Moves a consumer group's committed offsets on one topic, by request and approval, instead of running
`kafka-consumer-groups.sh` by hand. In the console: **Reset offsets** on the consumer group page, then **Offset resets**
in the menu. The API is `/api/v1/workspaces/{ws}/offset-resets` ([contract](../api/openapi.yaml)).

**Targets.** All partitions of the topic or chosen ones, each to `earliest`, `latest`, a `timestamp` (the first offset
at or after it, from the time index; the end if there is none), an explicit `offset` per partition, or a `shift` by N
records (negative reads again; a partition without a commit cannot be shifted). Every new offset is clamped to the
partition's start and end offsets.

**Plan.** Made when the request is made and changes nothing in Kafka: per partition the committed offset, the new one,
and how many records would be skipped or read again.

**Lifecycle.** `pending`, then `applied` or `failed`; or `rejected`, `cancelled` or `expired` (unapproved after
`streamcore.replay.approval-window`). `approved` lasts only while the offsets are written; one left so for 10 minutes
(the process stopped) is marked `failed`, and you should check the group's offsets. A repeated `Idempotency-Key`
returns the existing request.

**Roles and approval.** As for replays. An operator may make, reject or cancel a request and approve one on a sandbox
cluster. On any other cluster approval needs an admin in a signed-in session who types the group id (`confirmGroup`),
and with `requireSecondApprover` on, not the person who made the request.

**Applying.** Approval first rereads the group's committed offsets: if one differs from the plan, or a planned offset
has left its partition (retention), it answers `409` and the request stays pending. **Only an empty group is reset.**
If the group has members the request fails with their number and nothing changes; StreamCore never removes members, so
stop the consumers first and make a new request. Offsets are written with the Admin call `alterConsumerGroupOffsets`.

**Kafka permissions** for the cluster's credentials: `Describe` and `Read` on the group, and `Describe` and `Read` on
the topic (the broker requires `Read` on both for an offset commit). A missing permission shows as a failed request
naming the Kafka error, for example `GroupAuthorizationException`.

**Audit.** `offset_reset.requested`, `.approved`, `.rejected`, `.cancelled`, `.applied`, `.failed`, `.expired`, with the
cluster, group, topic, number of partitions, target kind, counts and people. A request made from a diagnosis model's
proposal ([diagnostics](../diagnostics/README.md#proposed-actions)) has `proposedByModel: true` and `proposalReportId`.

## Reliability lab (milestone 5.3, ADR-0020)

The lab operations (`docs/api/openapi.yaml`, tag `lab`) run the `lab` library inside the control plane, against a **sandbox** cluster only. `viewer` can read the catalogue and runs; `operator` can start and cancel.

**Execution model.** `POST /lab/runs` validates the request (unknown experiment, cluster or bug: 400; cluster not a sandbox, unknown or too large a setting, `dependency_failure` without a reachable Toxiproxy: 422), inserts a `lab_runs` row with status `running`, audits `lab.run_started` and answers 202. A bounded executor (`streamcore.lab.max-concurrent-runs`, default 1 for the whole process) then calls `LabRunner` with the cluster's connection: the credentials are decrypted through `ClusterService.connection` and handed to the library as Kafka client properties; they are never written to `lab_runs`, the report, progress lines or logs. The runner's progress lines are stored (`progress`, latest only). When it returns, the status becomes `passed` or `failed` (an invariant failed; the `LabReport` is stored) or `error` (infrastructure problem; `error` holds the message) or `cancelled`, and `lab.run_finished` is audited with the status. `POST .../cancel` audits `lab.run_cancelled`, trips the run's cancellation token and answers 200 while the run is still cleaning up; poll the run for `cancelled`. Cancelling a finished run is 409.

**Concurrency.** One running run per workspace is enforced by a partial unique index on `lab_runs` (409). A second limit applies to the whole process (`max-concurrent-runs`); a run that cannot get a slot is also 409, with a different detail. All of this assumes a single control-plane instance.

**One code path to Kafka writes.** The library creates and deletes topics and produces records. The control plane reaches it only through `LabGateway`, whose `target()` method refuses any cluster that is not a sandbox before it decrypts credentials; the sandbox flag is checked again when the run starts executing. `WriteBoundaryTest` asserts that no other class names `LabRunner` or `LabCleanup` and that the lab package has no Kafka client of its own.

**Effects storage: the control plane's own database, in its own schema.** The sample consumer writes one row per processed event into `lab_effects_<runId>` and the lab drops the table afterwards. V5 creates the schema `lab_effects` (owned by the owner role) and grants the runtime role `USAGE, CREATE` on it only; the runtime role still cannot create or alter anything in the schema that holds StreamCore's tables, and `lab_runs` itself has no grant beyond select, insert and column updates. The lab connects with the control plane's datasource and `currentSchema=lab_effects`, so the tables it creates and the cleanup that lists `lab_effects_%` tables both stay in that schema. Trade-off: the effects tables are owned by the runtime role and the lab shares the control plane's connection limits and disk. If that is not acceptable, set `streamcore.lab.effects-jdbc-url`, `.effects-jdbc-user` and `.effects-jdbc-password` (from the environment, never a file in git) to a separate database where that user may create and drop tables; nothing else changes.

**Limits.** The experiment limits of the library apply (`GET /lab/experiments` lists them: at most 900 s, 1,000,000 events, 10,000 events/s, per-experiment ceilings). Progress is one line, 300 characters at most; an error message is cut at 500.

**Ownership and heartbeat (V7).** A run row records its owner (a random id per process) and `heartbeat_at`, refreshed every 10 s by the owner, which also reads `cancel_requested` then. An owner whose heartbeat finds that it no longer owns a `running` row (another instance closed it, for example past its deadline or as stale) stops the run at that heartbeat, logs a warning with the run id, and cleans up; the row keeps the status and error the closer wrote. Recovery (at startup and every 30 s) only closes runs whose heartbeat is older than 60 s or missing; a run of another live instance is left alone, and cancelling it only records the request, which the owner acts on at its next heartbeat. A start also closes, as `error` ("exceeded its maximum duration"), a running run of the workspace that is past its own `maxDurationSeconds` plus 2 minutes, and the final status update of a run is retried up to 4 times. **Restart behaviour.** A run does not survive the process. Every run still `running` in any workspace whose heartbeat is stale (found through a select-only recovery policy, `streamcore.lab_recovery`, set only by that code) is closed as status `error` with `error = "control plane restarted"` and a `lab.run_finished` audit event, and a background cleanup removes what that run, and only that run, left behind, matched by its run id: the `lab-<runId>-orders[-dlq]` topics and consumer group on its sandbox cluster, the `lab_effects_<runId>` table and the `lab-<runId>` Toxiproxy proxy. Resources of other runs are not touched. A run closed some other way while its process is already gone (a start past its deadline, or a cancel) is not cleaned up automatically; `streamcore-lab cleanup --older-than` removes its leftovers. The status is `error`, not `failed`, because `failed` means "an invariant failed" in the contract.

**Toxiproxy.** `streamcore.lab.toxiproxy-url` unset means `dependency_failure` answers 422 with "needs Toxiproxy and none is configured". If it is set, the control plane probes `GET /version` (2 s) before accepting the run and answers 422 when nothing answers, so the Compose stack, which sets the URL, behaves the same without the `lab` profile. In Compose the lab runs inside the `app` container: Toxiproxy reaches the pricing service as `app:<port>` (`STREAMCORE_LAB_TOXIPROXY_UPSTREAM_HOST=app`) and the sample consumer reaches the proxy as `toxiproxy:8666` (`..._CLIENT_HOST=toxiproxy`). The pricing service binds `0.0.0.0` for the duration of a run.

## Read-only guarantees

- Metadata, groups and offsets use only the Kafka `Admin` calls `describeCluster`, `listTopics`, `describeTopics`,
  `describeConfigs`, `listOffsets`, `listGroups`, `describeConsumerGroups` and `listConsumerGroupOffsets`. The one
  Admin write besides topic creation is `alterConsumerGroupOffsets`, for an approved offset reset.
- Events are read by a `KafkaConsumer` with no `group.id`, `enable.auto.commit=false`, `auto.offset.reset=none`,
  `assign()` and `seek()`, with `isolation.level=read_committed`. It never commits.
- Browsing creates no topic, deletes nothing and commits no offset. The control plane writes to Kafka in four places:
  the replay package produces records, topic creation creates one topic on request, and the lab (sandboxes only) does
  both and cleans up; an approved offset reset changes one group's committed offsets. A source-scan test enforces it. An integration test compares the
  cluster's topics, consumer groups and committed offsets before and after browsing.
- All clients use `client.id=streamcore-control-plane` and are closed after each request (each SSE stream owns one Admin
  client until it ends).
- Deleting a registered cluster only removes the row in PostgreSQL.

## Limits

- Event pages: at most 200 records; a scan reads at most 10,000 records or 5 seconds, whichever comes first. If that
  ends the scan early, `scanLimitReached` is `true` and `nextOffset` says where to resume.
- Previews are cut to `streamcore.events.preview-bytes` (default 4 KiB) on a UTF-8 code point boundary. For base64 the
  source bytes are cut first so the text never exceeds the limit.
- `fromEnd` is at most 10,000. List pages are at most 200. The `filter` is at most 200 characters.
- `messageCount` of a topic is the sum of (end offset minus start offset); it over-counts compacted and transactional
  topics.
- SSE: at most 16 streams per process and 4 per workspace, each ends after 5 minutes (the client reconnects), one sample every 1 to 60 seconds (default 2), keep-alive comment every 15 seconds.
- Consumer: `max.poll.records=500`, `fetch.max.bytes=4 MiB`.
- Audit list pages are at most 200 rows; verification reads the chain in batches.

## Workspace guardrails (ADR-0026)

Two settings per workspace, both off by default. `GET /api/v1/workspaces/{ws}/settings` (any member) returns them;
`PATCH` on the same path changes them, for an owner in a signed-in session only (an API key or access token gets 403).
A change is audited as `workspace.settings_changed` with old and new values. The console shows them on the Settings page.

- **`requireSecondApprover`** (default `false`). The person who planned a production replay cannot approve it (403, "a
  second admin must approve this replay"). A replay planned with a key or token belongs to its creator or owner. Sandbox
  replays are unaffected; the planner may still reject or cancel. With only one admin or owner the response carries a
  `warning`: production replays that person plans cannot be approved until a second admin joins (an operator's plan can
  still be approved by them).
- **`payloadMinRole`** (default `viewer`). Below this role, events (event browser and DLQs) and replay samples have
  `redacted: true`, `text: null` in key, value and header values, and `dlq: null`. Partition, offset, timestamp, sizes
  and header names remain. A non-empty `filter`, when browsing or planning a replay, is 403, and a stored replay's filter
  is returned as null. Lab reports are not affected: the keys they can name are synthetic. This limits what StreamCore
  shows, not who can read Kafka.

## Creating topics (ADR-0032)

`POST /api/v1/workspaces/{ws}/clusters/{clusterId}/topics` takes `name`, `partitions`, `replicationFactor` and optional
`configs` (only `retention.ms` and `cleanup.policy`). On a sandbox cluster an operator may, also with an API key or
access token. On any other cluster it needs an admin in a signed-in session and `confirmTopic` equal to the name. The name
follows Kafka's rules and may not start with `__`; partitions are limited by `streamcore.topics.max-partitions`, the
replication factor by the broker count. An existing name is 409 and more than `creations-per-minute` is 429. Success is
201 and the audit event `topic.created`. There is no delete: see the ADR. The console offers it on the topics list and in
the replay form's target field; the CLI has `topics create`.

## Account and workspace changes

`PATCH /api/v1/me` (signed-in session only) changes `displayName`, `email` or both. A new email needs `currentPassword`,
is refused for an account without a password and for a user provisioned by SCIM in any workspace, must be unused
(compared without case), ends the user's other sessions and pending password reset links, and is audited as
`auth.email_changed`. The address is not verified. Single sign-on finds users by issuer and subject, so it is unaffected,
but SCIM no longer treats a changed address as proof that an account is the person it provisions (threat T-33).

Renaming (`PATCH /api/v1/workspaces/{ws}`) and deleting (`DELETE`, body `confirmName`) a workspace are for an owner in a
signed-in session. Deletion is refused while a replay or lab run is running, or if no other workspace would have an owner.
It removes the workspace's rows in one transaction and changes nothing on Kafka. The workspace's audit chain is kept, and
the global chain records `workspace.deleted` with its length and head hash (ADR-0033, threat T-34).

## Redaction (threats T-9 and T-35)

- A value is decoded in this order: null stays null; valid UTF-8 that parses as a JSON object or array is `json`; other
  valid UTF-8 is `utf8`; anything else is `base64`.
- **By name.** For `json`, every field whose name is redacted gets the value `"[REDACTED]"`, in nested objects and
  arrays, and the document is re-serialised compactly. A header with such a name has its value replaced too. Names are
  compared in lower case without separators. A name is redacted when it is on the configured list (below), when it
  contains `email`, `phone`, `mobile`, `address`, `password`, `secret`, `token`, `creditcard`, `debitcard` or
  `cardnumber` (`mobileNumber`, `customer_email`, `authToken`), or when `ssn`, `card` or `iban` is one of its words
  (`userSSN`, `payment-card`; not `className` or `discardReason`).
- **By value.** In every text (keys, values, header values, failure reasons, JSON field names), whatever it is called,
  email addresses become `[email]`, phone numbers `[phone]` and Luhn-valid card numbers `[card]`; only the match is
  replaced ([ADR-0034](../adr/0034-value-pattern-masking.md) has the exact shapes). Bare digit runs are never phone
  numbers. Base64 content holding one of these is shown as `[REDACTED]` as a whole.
- `redacted` is `true` when something was replaced or masked.
- The `filter` parameter matches the redacted text of the key and value, so it cannot be used to probe a hidden value.
- The configured list (`streamcore.events.redact-fields`, which replaces the default) covers credentials, card data,
  email, phone and address. Redaction is the same for every role, owners included; `payloadMinRole` decides who sees
  payloads at all. Replay copies the original bytes; only what StreamCore shows is redacted.
- Limitation: pattern masking is best effort. Name matching applies only to JSON and headers; a password inside plain
  text or malformed JSON, a person's name, a postal address in a sentence, a phone number written without `+`, the
  North American shape or a leading `0`, and encodings the control plane does not parse (Avro, Protobuf) can be shown
  as is. Header names are not masked. Event payloads are never logged and never stored.

## Webhooks (ADR-0029)

Admins manage endpoints at `/api/v1/workspaces/{ws}/webhooks`: `GET`, `POST`, `GET`, `PATCH` and `DELETE` on `/{id}`, `POST /{id}/test` and `GET /{id}/deliveries`. Creating, changing and deleting need a console session. Events, signatures, retries, target rules and settings: [webhooks](../webhooks.md).

## Diagnostics (ADR-0023)

`/clusters/{clusterId}/diagnostics` collects a metadata snapshot and runs deterministic rules over it. See
[docs/diagnostics](../diagnostics/README.md).

## Errors

Every error is `application/problem+json` (RFC 9457): 400 validation (with an `errors` list of `field` and `message`),
401 (no or invalid session or key), 403 (role too low, bad CSRF), 404, 409 duplicate name, 429 (login rate limit, with `Retry-After`), 422 host not on the allowlist, 502 when Kafka cannot be reached or does not answer in time, 503
when 16 streams are open, and 500 with the detail `internal error` for anything unexpected (logged server-side, never
with a stack trace in the response).

## Security headers and static files

Every response carries `Content-Security-Policy` (`default-src 'self'; script-src 'self'; style-src 'self'; img-src
'self' data:; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'`),
`X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer` and `X-Frame-Options: DENY`.

The service serves `classpath:/static/`. A `GET` that accepts `text/html`, is not under `/api/` or `/health/` and whose
last path segment has no dot gets `index.html`, so client-side routes work. Missing API paths return a 404 problem,
never HTML.

## Tests

```sh
./gradlew :control-plane:test
```

Docker must be running: the integration tests start one `postgres:17-alpine` (with the real role script) and one `apache/kafka:4.4.0` container
(Testcontainers) per test JVM. Unit tests cover bootstrap parsing and the allowlist, cursors, payload decoding and
redaction, and problem mapping. A contract test checks that the routes under `/api/` and `/health/` are exactly the
(method, path) pairs in `docs/api/openapi.yaml`.

Security tests: `RoleMatrixTest` (every operation against every role and caller kind), `TenantIsolationTest`, `AuthTest`,
`ApiKeyTest`, `InvitesAndMembersTest`, `AuditTest`, `MigrationTest` (Phase 3 schema with data migrates), `SqlRuleTest`
(no string-built SQL) and `LoginRateLimiterTest`.

## Third-party data

`src/main/resources/auth/common-passwords.txt` is the Xato top-10,000 list from
[SecLists](https://github.com/danielmiessler/SecLists) (MIT); see `common-passwords.LICENSE` next to it.
