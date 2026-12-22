-- Phase 8: diagnostic reports (ADR-0023). Runs as the owner role. ${appRole} is the runtime role.
-- The snapshot holds cluster metadata only: no record payloads, keys, headers or credentials.
create table diagnostic_reports (
    id           uuid primary key,
    workspace_id uuid not null references workspaces (id) on delete cascade,
    cluster_id   uuid not null,
    status       text not null check (status in ('RUNNING', 'DONE', 'FAILED')),
    started_at   timestamptz not null,
    finished_at  timestamptz,
    started_by   text not null,
    snapshot     jsonb,
    findings     jsonb not null,
    model        jsonb not null,
    error        text,
    constraint diagnostic_reports_cluster_fk foreign key (cluster_id, workspace_id)
        references clusters (id, workspace_id) on delete cascade,
    constraint diagnostic_reports_finished_check check ((status = 'RUNNING') = (finished_at is null))
);
create index diagnostic_reports_cluster_started_idx
    on diagnostic_reports (workspace_id, cluster_id, started_at desc, id desc);
-- At most one running report per cluster, enforced by the database.
create unique index diagnostic_reports_one_running_idx on diagnostic_reports (cluster_id) where status = 'RUNNING';

alter table diagnostic_reports enable row level security;
alter table diagnostic_reports force row level security;
create policy diagnostic_reports_workspace on diagnostic_reports
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);

grant select, insert on diagnostic_reports to ${appRole};
grant update (status, finished_at, snapshot, findings, model, error) on diagnostic_reports to ${appRole};
