-- Phase 5: sandbox clusters, per-topic settings (DLQ marking) and replay jobs (ADR-0019).
-- Runs as the owner role. ${appRole} is the runtime role (flyway placeholder).

-- 1. sandbox flag. Replay targets a sandbox without the production confirmation; set by an admin.
alter table clusters add column is_sandbox boolean not null default false;

-- Lets child tables carry the workspace and still be tied to a cluster of that same workspace.
alter table clusters add constraint clusters_id_workspace_key unique (id, workspace_id);

-- 2. StreamCore's own settings for a topic. A missing row, or dlq null, means "by name convention".
create table topic_settings (
    cluster_id   uuid not null,
    workspace_id uuid not null references workspaces (id) on delete cascade,
    topic        text not null,
    dlq          boolean,
    updated_at   timestamptz not null,
    primary key (cluster_id, topic),
    constraint topic_settings_cluster_fk foreign key (cluster_id, workspace_id)
        references clusters (id, workspace_id) on delete cascade
);
create index topic_settings_workspace_idx on topic_settings (workspace_id);

alter table topic_settings enable row level security;
alter table topic_settings force row level security;
create policy topic_settings_workspace on topic_settings
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);

-- 3. replay jobs. source, target, options and plan are the JSON of the API objects; the cluster ids are repeated as
-- columns (no foreign key: a job outlives a deleted cluster as history) so that "one running job per target cluster"
-- is a plain query.
create table replay_jobs (
    id                 uuid primary key,
    workspace_id       uuid not null references workspaces (id) on delete cascade,
    idempotency_key    text not null,
    status             text not null check (status in
        ('planned', 'approved', 'running', 'succeeded', 'failed', 'cancelled', 'rejected', 'expired')),
    source             jsonb not null,
    target             jsonb not null,
    options            jsonb not null,
    plan               jsonb not null,
    source_cluster_id  uuid not null,
    target_cluster_id  uuid not null,
    records_done       bigint not null default 0 check (records_done >= 0),
    last_source_offset bigint,
    requested_by       uuid not null references users (id),
    approved_by        uuid references users (id),
    cancel_requested   boolean not null default false,
    lease_owner        text,
    lease_until        timestamptz,
    created_at         timestamptz not null,
    updated_at         timestamptz not null,
    expires_at         timestamptz not null,
    error              text,
    constraint replay_jobs_key_unique unique (workspace_id, idempotency_key),
    constraint replay_jobs_lease_complete check ((lease_owner is null) = (lease_until is null))
);
create index replay_jobs_workspace_created_idx on replay_jobs (workspace_id, created_at desc, id desc);
create index replay_jobs_work_idx on replay_jobs (status, lease_until) where status in ('approved', 'running');
create index replay_jobs_expiry_idx on replay_jobs (expires_at) where status = 'planned';
create index replay_jobs_target_idx on replay_jobs (workspace_id, target_cluster_id) where status = 'running';
create index replay_jobs_requested_by_idx on replay_jobs (requested_by);
create index replay_jobs_approved_by_idx on replay_jobs (approved_by);

alter table replay_jobs enable row level security;
alter table replay_jobs force row level security;
create policy replay_jobs_workspace on replay_jobs
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);
-- The replay worker has to find work in every workspace. Like the audit log's global chain, that is a transaction-local
-- setting that only the worker sets, and it opens SELECT only: it learns which job (and workspace) to look at, then
-- claims and runs it inside that workspace's own scope, so every write is still under the workspace policy above.
create policy replay_jobs_worker_select on replay_jobs for select
    using (current_setting('streamcore.replay_worker', true) = 'on');

-- 4. grants: nothing about a job's identity, source, target, options or plan can change after creation
grant select, insert, update, delete on topic_settings to ${appRole};
grant select, insert on replay_jobs to ${appRole};
grant update (status, records_done, last_source_offset, approved_by, cancel_requested, lease_owner, lease_until,
              updated_at, error) on replay_jobs to ${appRole};
