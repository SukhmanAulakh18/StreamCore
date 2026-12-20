-- Milestone 5.3: reliability lab runs (ADR-0020). Runs as the owner role. ${appRole} is the runtime role.

-- 1. The lab's effects tables. The sample consumer writes one row per processed event into a table
-- lab_effects_<runId> that the lab creates before and drops after a run. They live in their own schema so that the
-- runtime role needs CREATE only there: it still cannot create or alter anything in the schema that holds the
-- control plane's tables. The lab connects with currentSchema=lab_effects (see docs/control-plane/README.md).
create schema lab_effects;
grant usage, create on schema lab_effects to ${appRole};

-- 2. lab runs. request is the validated POST body (experiment, cluster, config, sample bugs); report is the LabReport.
-- The cluster id is not a foreign key: a run outlives a deleted cluster as history.
create table lab_runs (
    id               uuid primary key,
    workspace_id     uuid not null references workspaces (id) on delete cascade,
    experiment       text not null,
    cluster_id       uuid not null,
    request          jsonb not null,
    status           text not null check (status in ('running', 'passed', 'failed', 'error', 'cancelled')),
    report           jsonb,
    progress         text,
    error            text,
    cancel_requested boolean not null default false,
    requested_by     uuid not null references users (id),
    started_at       timestamptz not null,
    finished_at      timestamptz,
    constraint lab_runs_finished_check check ((status = 'running') = (finished_at is null))
);
create index lab_runs_workspace_started_idx on lab_runs (workspace_id, started_at desc, id desc);
create index lab_runs_requested_by_idx on lab_runs (requested_by);
-- At most one running run per workspace, enforced by the database.
create unique index lab_runs_one_running_idx on lab_runs (workspace_id) where status = 'running';

alter table lab_runs enable row level security;
alter table lab_runs force row level security;
create policy lab_runs_workspace on lab_runs
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);
-- Startup recovery has to find runs a previous process left running, in every workspace. Select only, set only by that
-- code (like the replay worker); the repair itself runs inside each run's own workspace scope.
create policy lab_runs_recovery_select on lab_runs for select
    using (current_setting('streamcore.lab_recovery', true) = 'on');

grant select, insert on lab_runs to ${appRole};
grant update (status, report, progress, error, cancel_requested, finished_at) on lab_runs to ${appRole};
