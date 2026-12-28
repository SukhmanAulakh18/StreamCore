-- M12.4: signed webhooks (ADR-0029). Runs as the owner role. ${appRole} is the runtime role.
-- The secret (HMAC key, Slack URL or PagerDuty routing key) is envelope encrypted like cluster credentials (ADR-0017).
create table webhook_endpoints (
    id                uuid primary key,
    workspace_id      uuid not null references workspaces (id) on delete cascade,
    name              text not null check (char_length(name) between 1 and 64),
    url               text not null,
    format            text not null check (format in ('json', 'slack', 'pagerduty')),
    events            text[] not null,
    secret_ciphertext bytea not null,
    secret_key_id     text not null,
    enabled           boolean not null default true,
    created_by        uuid not null references users (id),
    created_at        timestamptz not null,
    unique (id, workspace_id)
);
create index webhook_endpoints_workspace_idx on webhook_endpoints (workspace_id, created_at desc, id desc);

-- The outbox. A row is written in the transaction of the event that caused it and sent later by the worker.
create table webhook_deliveries (
    id               uuid primary key,
    endpoint_id      uuid not null,
    workspace_id     uuid not null references workspaces (id) on delete cascade,
    event            text not null,
    payload          jsonb not null,
    status           text not null check (status in ('pending', 'delivered', 'failed')),
    attempts         integer not null default 0,
    next_attempt_at  timestamptz not null,
    last_status_code integer,
    last_error       text check (char_length(last_error) <= 200),
    created_at       timestamptz not null,
    delivered_at     timestamptz,
    constraint webhook_deliveries_endpoint_fk foreign key (endpoint_id, workspace_id)
        references webhook_endpoints (id, workspace_id) on delete cascade
);
create index webhook_deliveries_due_idx on webhook_deliveries (workspace_id, next_attempt_at) where status = 'pending';
create index webhook_deliveries_endpoint_idx on webhook_deliveries (endpoint_id, created_at desc, id desc);

alter table webhook_endpoints enable row level security;
alter table webhook_endpoints force row level security;
create policy webhook_endpoints_workspace on webhook_endpoints
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);

alter table webhook_deliveries enable row level security;
alter table webhook_deliveries force row level security;
create policy webhook_deliveries_workspace on webhook_deliveries
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);
-- The delivery worker finds which workspaces have work (select only), then works inside that workspace.
create policy webhook_deliveries_worker on webhook_deliveries for select
    using (current_setting('streamcore.webhook_worker', true) = 'on');

grant select, insert, delete on webhook_endpoints to ${appRole};
grant update (name, events, enabled, secret_ciphertext, secret_key_id) on webhook_endpoints to ${appRole};
grant select, insert on webhook_deliveries to ${appRole};
grant update (status, attempts, next_attempt_at, last_status_code, last_error, delivered_at)
    on webhook_deliveries to ${appRole};
