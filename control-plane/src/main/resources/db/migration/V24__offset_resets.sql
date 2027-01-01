-- ADR-0038: consumer group offset resets, requested and approved like replays. Runs as the owner role. ${appRole} is
-- the runtime role. No foreign key to clusters: a request outlives a deleted cluster as history.
create table offset_resets (
    id                 uuid primary key,
    workspace_id       uuid not null references workspaces (id) on delete cascade,
    idempotency_key    text not null,
    status             text not null check (status in
        ('pending', 'approved', 'applied', 'failed', 'rejected', 'cancelled', 'expired')),
    cluster_id         uuid not null,
    cluster_name       text,
    group_id           text not null,
    topic              text not null,
    target             jsonb not null,
    reason             text not null,
    plan               jsonb not null,
    requested_by       uuid not null references users (id),
    approved_by        uuid references users (id),
    -- The diagnostic report whose proposal a person made this request from; there is no update grant, so the label
    -- cannot be removed.
    proposal_report_id uuid,
    created_at         timestamptz not null,
    updated_at         timestamptz not null,
    expires_at         timestamptz not null,
    error              text,
    constraint offset_resets_key_unique unique (workspace_id, idempotency_key)
);
create index offset_resets_workspace_created_idx on offset_resets (workspace_id, created_at desc, id desc);
create index offset_resets_open_idx on offset_resets (status, updated_at) where status in ('pending', 'approved');
create index offset_resets_cluster_idx on offset_resets (workspace_id, cluster_id);
create index offset_resets_requested_by_idx on offset_resets (requested_by);
create index offset_resets_approved_by_idx on offset_resets (approved_by);
create index offset_resets_report_idx on offset_resets (proposal_report_id) where proposal_report_id is not null;

alter table offset_resets enable row level security;
alter table offset_resets force row level security;
create policy offset_resets_workspace on offset_resets
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);
-- The expiry sweep finds work in every workspace, as the replay worker does (V4): SELECT only.
create policy offset_resets_worker_select on offset_resets for select
    using (current_setting('streamcore.replay_worker', true) = 'on');

-- Nothing about a request's group, topic, target, plan or requester can change after creation.
grant select, insert on offset_resets to ${appRole};
grant update (status, approved_by, updated_at, error, cluster_name) on offset_resets to ${appRole};
