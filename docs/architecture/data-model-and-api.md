# Data model and API proposal

Status: proposal for Phase 3–4. Written as a contract to review before implementation. The OpenAPI file (`control-plane/src/main/resources/openapi.yaml`) is written from this before any endpoint code.

## PostgreSQL schema (metadata only; ADR-0005)

```sql
-- every table: created_at timestamptz not null default now()
users              (id uuid pk, email text unique not null check (email = lower(email)), password_hash text not null,
                    display_name text, created_at)                       -- Argon2id
workspaces         (id uuid pk, slug text unique not null check (slug ~ '^[a-z0-9][a-z0-9-]{2,39}$' or slug = 'local'),
                    name text not null, require_second_approver boolean not null default false,
                    payload_min_role text not null default 'viewer')      -- guardrails, ADR-0026
memberships        (workspace_id fk, user_id fk, role text not null check (role in ('owner','admin','operator','viewer')),
                    pk (workspace_id, user_id))
invites            (id uuid pk, workspace_id fk, email text, role text, token_hash bytea unique, created_by fk,
                    expires_at, accepted_at, revoked_at)                 -- partial index on open invites
api_keys           (id uuid pk, workspace_id fk, key_id text unique not null, secret_hash bytea not null, role text,
                    created_by fk, expires_at, last_used_at, revoked_at) -- key = sc_<key_id>_<secret>; SHA-256 of the secret
spring_session, spring_session_attributes   -- Spring Session JDBC; state is the attribute sc.userId
clusters           (id uuid pk, workspace_id fk, name text not null, bootstrap text not null,
                    security_protocol text not null, credentials_ciphertext bytea, credentials_key_id text, credential_summary jsonb,
                    is_sandbox boolean not null default false, unique (workspace_id, name))
topic_settings     (cluster_id, workspace_id, topic text, dlq boolean null, updated_at,
                    pk (cluster_id, topic), fk (cluster_id, workspace_id) -> clusters on delete cascade)
                                                  -- V4, under RLS; dlq null/no row = name convention (ADR-0019)
replay_jobs        (id uuid pk, workspace_id fk, idempotency_key text, status text check (status in ('planned','approved',
                    'running','succeeded','failed','cancelled','rejected','expired')), source jsonb, target jsonb, options jsonb,
                    plan jsonb, source_cluster_id, target_cluster_id, records_done bigint, last_source_offset bigint,
                    requested_by fk users, approved_by fk users, cancel_requested boolean, lease_owner text, lease_until,
                    created_at, updated_at, expires_at, error text,
                    unique (workspace_id, idempotency_key))   -- V4, under RLS; plus a SELECT-only worker policy
experiments        (id uuid pk, workspace_id fk, name text, kind text, config jsonb not null, invariants jsonb not null)
experiment_runs    (id uuid pk, experiment_id fk, status text, started_at, finished_at,
                    baseline jsonb, measurements jsonb, invariant_results jsonb, log_uri text)
benchmark_results  (id uuid pk, workspace_id fk null, suite text, git_sha text, environment jsonb not null,
                    parameters jsonb not null, results jsonb not null)   -- environment = hardware, OS, JVM flags
diagnostic_reports (id uuid pk, workspace_id fk, cluster_id fk, findings jsonb not null,
                    evidence jsonb not null, model text null)          -- model null = rules only
audit_events       (id bigserial pk, chain text not null, workspace_id fk null, actor_type text, actor_id uuid,
                    actor_label text, action text, target text, details jsonb, at timestamptz,
                    prev_hash bytea, hash bytea not null)   -- append-only, hash-chained per chain ('ws:<uuid>' or 'global')
```
Indexes: every foreign key; `audit_events (chain, id)` and `(workspace_id, id desc)`; `replay_jobs (workspace_id, status)`; `experiment_runs (experiment_id, started_at desc)`.

**Implemented (Phase 4.1):** `users`, `workspaces`, `memberships`, `invites`, `api_keys`, the Spring Session tables, `clusters` and `audit_events` (migration `V2__identity_rls_audit.sql`). Phase 4.2 (`V3__cluster_credentials.sql`) adds to `clusters` the encrypted `credentials_ciphertext`, its `credentials_key_id` and the non-secret `credential_summary` (all null or all set) and widens `security_protocol` to `PLAINTEXT`, `SSL`, `SASL_PLAINTEXT`, `SASL_SSL`; the envelope format is in the control-plane README. Two database roles: `streamcore_owner` runs Flyway; `streamcore_app` is the runtime role (no DDL; `audit_events` select and insert only). Row-level security (enabled and forced) on `clusters` and `audit_events` uses the transaction-local setting `streamcore.workspace_id`. A trigger rejects UPDATE, DELETE and TRUNCATE of `audit_events`. `V10__login_attempts.sql` adds `login_attempts` (login rate limiter state: kind, SHA-256 of the email or address, failure count, block and slot times), written before authentication and therefore not under row-level security. Other tables above are still proposals.

**Not stored:** event payloads, offsets or lag history (lag is computed live from Kafka and exported to Prometheus for history).

## REST API (`/api/v1`)
Conventions:
- JSON everywhere, with cursor pagination (`?limit=50&cursor=…` → `{items, nextCursor}`, limit ≤ 200).
- Errors use RFC 9457 problem details: `{type, title, status, detail, instance, errors[]}`.
- Auth is a session cookie (console) or `Authorization: Bearer sc_…` (API keys).
- Every mutation accepts an `Idempotency-Key` header.

| Method and path | Purpose | Min role |
|---|---|---|
| `POST /auth/register`, `POST /auth/login`, `POST /auth/logout` | accounts | — |
| `GET /workspaces`, `POST /workspaces` | list, create | member |
| `GET/POST/DELETE /workspaces/{ws}/api-keys[/{id}]` | keys (secret shown once) | admin |
| `GET/POST /workspaces/{ws}/clusters`, `GET/PATCH/DELETE …/clusters/{id}` | register clusters; credentials write-only | admin |
| `POST …/clusters/{id}/test-connection` | validate reachability and auth | admin |
| `GET …/clusters/{id}/topics`, `GET …/topics/{topic}` | metadata, partitions, configuration | viewer |
| `POST …/clusters/{id}/topics` | create a topic (ADR-0032) | operator on a sandbox, else admin |
| `GET …/topics/{topic}/events?partition=&fromOffset=&limit=&filter=` | browse events (redacted, truncated) | viewer |
| `GET …/clusters/{id}/consumer-groups`, `…/{group}` | groups, per-partition lag | viewer |
| `GET …/clusters/{id}/stream` (SSE) | live lag and throughput samples | viewer |
| `POST …/replays` (`dryRun: true` first) → `POST …/replays/{id}/approve` | controlled replay | operator; production target needs admin |
| `POST …/experiments`, `POST …/experiments/{id}/runs`, `GET …/runs/{id}` | lab | operator |
| `GET …/benchmarks` | benchmark reports | viewer |
| `POST …/diagnostics` | run diagnostics → report with evidence | viewer |
| `GET …/audit-events` | audit history | admin |
| `GET /health/live`, `GET /health/ready` | probes | — |

## Engine protocol v1 (Phase 2; separate from the REST API)
Length-prefixed binary frames: `int32 size | int16 apiKey | int16 version | int32 correlationId | body`. APIs: `PRODUCE`, `FETCH`, `METADATA`, `HEALTH`, `COMMIT_OFFSET`, `FETCH_OFFSET`. Maximum frame 1 MiB by default; unknown `apiKey` or `version` gets an error response, never a disconnect without one. Documented in `docs/engine/protocol.md` when implemented.
