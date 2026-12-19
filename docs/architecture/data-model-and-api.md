# Data model and API proposal

Status: proposal for Phase 3–4. Written as a contract to review before implementation. The OpenAPI file (`control-plane/src/main/resources/openapi.yaml`) is written from this before any endpoint code.

## PostgreSQL schema (metadata only; ADR-0005)

```sql
-- every table: created_at timestamptz not null default now()
users              (id uuid pk, email citext unique not null, password_hash text, display_name text, disabled_at timestamptz)
workspaces         (id uuid pk, slug text unique not null check (slug ~ '^[a-z0-9-]{3,40}$'), name text not null)
memberships        (workspace_id fk, user_id fk, role text not null check (role in ('owner','admin','operator','viewer')),
                    pk (workspace_id, user_id))
api_keys           (id uuid pk, workspace_id fk, prefix text unique not null, key_hash bytea not null,
                    scopes text[] not null, expires_at timestamptz, last_used_at timestamptz, revoked_at timestamptz)
clusters           (id uuid pk, workspace_id fk, name text not null, bootstrap text not null,
                    security_protocol text not null, credentials_ciphertext bytea, credentials_key_id text,
                    is_sandbox boolean not null default false, unique (workspace_id, name))
topic_settings     (cluster_id fk, topic text, json_schema jsonb, redaction_rules jsonb, is_dlq boolean,
                    pk (cluster_id, topic))          -- StreamCore's own settings; Kafka stays the source of truth for topics
replay_jobs        (id uuid pk, workspace_id fk, idempotency_key text, source_cluster fk, source_topic text,
                    partition int, from_offset bigint, to_offset bigint, target_cluster fk, target_topic text,
                    status text check (status in ('pending','dry_run','running','succeeded','failed','cancelled')),
                    records_planned bigint, records_done bigint, requested_by fk users, approved_by fk users,
                    unique (workspace_id, idempotency_key))
experiments        (id uuid pk, workspace_id fk, name text, kind text, config jsonb not null, invariants jsonb not null)
experiment_runs    (id uuid pk, experiment_id fk, status text, started_at, finished_at,
                    baseline jsonb, measurements jsonb, invariant_results jsonb, log_uri text)
benchmark_results  (id uuid pk, workspace_id fk null, suite text, git_sha text, environment jsonb not null,
                    parameters jsonb not null, results jsonb not null)   -- environment = hardware, OS, JVM flags
diagnostic_reports (id uuid pk, workspace_id fk, cluster_id fk, findings jsonb not null,
                    evidence jsonb not null, model text null)          -- model null = rules only
audit_events       (id bigserial pk, workspace_id fk, actor_type text, actor_id uuid, action text, target text,
                    details jsonb, prev_hash bytea, hash bytea not null)   -- append-only, hash-chained
```
Indexes: every foreign key; `audit_events (workspace_id, id desc)`; `replay_jobs (workspace_id, status)`; `experiment_runs (experiment_id, started_at desc)`.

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
