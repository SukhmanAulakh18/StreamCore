# ADR-0018: Tenant isolation with row-level security; a hash-chained audit log

## Status
Accepted (2026-12-19). Implemented in Phase 4.

## Context
Several workspaces share one PostgreSQL database. One missing `WHERE workspace_id = ?` would leak another team's clusters (threat T-1). Security-relevant actions need a record that the application itself cannot quietly rewrite (T-13).

## Options considered
For isolation:
1. Application checks only
2. A schema or database per workspace
3. Application checks plus PostgreSQL row-level security (RLS) as a second layer

For the audit log:
1. An ordinary table
2. An append-only table protected by database permissions
3. Option 2 plus a hash chain, so any change to past rows is detectable

## Decision
- **Two database roles.** `streamcore_owner` owns the schema and runs Flyway migrations. `streamcore_app` is the runtime role and gets only the privileges it needs, table by table. The app never connects as the owner. In Docker Compose an init script creates both; for other deployments the setup is documented.
- **Isolation, layer 1.** The workspace is resolved from the path and checked against the principal's membership before a controller runs (ADR-0016). Every repository method takes the workspace id as a parameter.
- **Isolation, layer 2.** Tables holding workspace data have `ENABLE` and `FORCE ROW LEVEL SECURITY`, with a policy `workspace_id = current_setting('streamcore.workspace_id', true)::uuid`. The application sets that value with `set_config('streamcore.workspace_id', ?, true)` (transaction-local) at the start of every transaction that touches workspace data. Without it, queries return no rows, so the failure mode is "nothing visible", not "everything visible". Tables used before a workspace is known (users, sessions, the API key lookup) are not under RLS and are accessed only through narrow queries.
- **Audit log.** `audit_events` stores actor, action, target, a JSON details object (no secrets, no payloads) and a SHA-256 hash: `hash = SHA-256(prev_hash || canonical JSON of the event)`. The chain runs per workspace, with one global chain for events that belong to no workspace (registration, failed logins). Appends to a chain are serialised with a transaction-scoped advisory lock keyed by the chain. `streamcore_app` has `INSERT` and `SELECT` on the table and nothing else; a trigger also rejects `UPDATE`, `DELETE` and `TRUNCATE`. A verification routine recomputes the chain and reports the first broken link; it is exposed as an admin endpoint.
- **What is audited:** login success and failure, logout, registration, invites, role changes, API key create and revoke, cluster create, update and delete, credential changes (never their values), and test-connection attempts.

## Reasons
- RLS turns a forgotten filter from a data leak into an empty result, and it is enforced by the database for every query, including future ones.
- A schema per workspace makes migrations and connection pooling much harder for little gain at this scale.
- Permissions stop the application from rewriting history; the hash chain also detects edits made with the owner role or directly on disk.

## Trade-offs
- Every workspace transaction pays for one `set_config` call.
- Developers must remember that RLS hides rows when the setting is missing; tests catch this quickly because the result is empty, not wrong.
- The hash chain proves that history was changed, not who changed it; anchoring the head hash outside the database (for example in logs) is a later option.

## Validation
A tenant isolation test suite: two workspaces with data in each, then every endpoint called by a member of one with ids from the other must return 404, and a direct query as `streamcore_app` without the setting must return zero rows. Database permission tests: `UPDATE` and `DELETE` on `audit_events` as `streamcore_app` fail. Chain tests: verification passes and then fails after a row is edited as the owner.

## Revisit when
A hosted multi-tenant edition needs stronger isolation (separate databases for large tenants) or external anchoring of the audit chain.
