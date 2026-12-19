-- Phase 4: workspaces get uuid ids and slugs, accounts, memberships, invites, API keys, sessions, an audit
-- log, and row-level security on workspace data (ADR-0016, ADR-0018).
-- Runs as the owner role. ${appRole} is the runtime role (flyway placeholder, default streamcore_app).

-- 1. workspaces: text id -> uuid id + slug. The existing 'local' row keeps slug 'local'.
alter table workspaces add column new_id uuid not null default gen_random_uuid();
alter table workspaces add column slug text;
update workspaces set slug = id;
alter table workspaces alter column slug set not null;

alter table clusters add column new_workspace_id uuid;
update clusters c set new_workspace_id = w.new_id from workspaces w where c.workspace_id = w.id;
alter table clusters alter column new_workspace_id set not null;

alter table clusters drop constraint clusters_workspace_id_fkey;
alter table clusters drop constraint clusters_workspace_id_name_key;
drop index clusters_workspace_created_idx;
alter table clusters drop column workspace_id;
alter table clusters rename column new_workspace_id to workspace_id;

alter table workspaces drop column id;
alter table workspaces rename column new_id to id;
alter table workspaces add constraint workspaces_pkey primary key (id);
alter table workspaces add constraint workspaces_slug_key unique (slug);
alter table workspaces add constraint workspaces_slug_check
    check (slug ~ '^[a-z0-9][a-z0-9-]{2,39}$' or slug = 'local');

alter table clusters add constraint clusters_workspace_fk foreign key (workspace_id) references workspaces (id);
alter table clusters add constraint clusters_workspace_name_key unique (workspace_id, name);
create index clusters_workspace_created_idx on clusters (workspace_id, created_at desc, id);

-- 2. identity
create table users (
    id            uuid primary key default gen_random_uuid(),
    email         text not null unique check (email = lower(email)),
    display_name  text not null,
    password_hash text not null,
    created_at    timestamptz not null default now()
);

create table memberships (
    workspace_id uuid not null references workspaces (id) on delete cascade,
    user_id      uuid not null references users (id) on delete cascade,
    role         text not null check (role in ('viewer', 'operator', 'admin', 'owner')),
    created_at   timestamptz not null default now(),
    primary key (workspace_id, user_id)
);
create index memberships_user_idx on memberships (user_id);

create table invites (
    id           uuid primary key default gen_random_uuid(),
    workspace_id uuid not null references workspaces (id) on delete cascade,
    token_hash   bytea not null unique,
    role         text not null check (role in ('viewer', 'operator', 'admin', 'owner')),
    note         text,
    created_by   uuid not null references users (id),
    created_at   timestamptz not null default now(),
    expires_at   timestamptz not null,
    used_at      timestamptz,
    used_by      uuid references users (id),
    revoked_at   timestamptz
);
create index invites_open_idx on invites (workspace_id, created_at desc)
    where used_at is null and revoked_at is null;
create index invites_created_by_idx on invites (created_by);

create table api_keys (
    id           uuid primary key default gen_random_uuid(),
    workspace_id uuid not null references workspaces (id) on delete cascade,
    key_id       text not null unique,
    secret_hash  bytea not null,
    name         text not null,
    role         text not null check (role in ('viewer', 'operator', 'admin')),
    created_by   uuid not null references users (id),
    created_at   timestamptz not null default now(),
    expires_at   timestamptz,
    last_used_at timestamptz,
    revoked_at   timestamptz
);
create index api_keys_workspace_created_idx on api_keys (workspace_id, created_at desc, id desc);
create index api_keys_creator_idx on api_keys (workspace_id, created_by);

-- 3. Spring Session JDBC (schema-postgresql.sql from spring-session-jdbc 4.2.0, unchanged)
create table spring_session (
    primary_id            char(36) not null,
    session_id            char(36) not null,
    creation_time         bigint not null,
    last_access_time      bigint not null,
    max_inactive_interval int not null,
    expiry_time           bigint not null,
    principal_name        varchar(100),
    constraint spring_session_pk primary key (primary_id)
);
create unique index spring_session_ix1 on spring_session (session_id);
create index spring_session_ix2 on spring_session (expiry_time);
create index spring_session_ix3 on spring_session (principal_name);

create table spring_session_attributes (
    session_primary_id char(36) not null,
    attribute_name     varchar(200) not null,
    attribute_bytes    bytea not null,
    constraint spring_session_attributes_pk primary key (session_primary_id, attribute_name),
    constraint spring_session_attributes_fk foreign key (session_primary_id)
        references spring_session (primary_id) on delete cascade
);

-- 4. audit log: append-only, hash-chained per chain ('ws:<uuid>' or 'global')
create table audit_events (
    id           bigserial primary key,
    chain        text not null,
    workspace_id uuid references workspaces (id),
    at           timestamptz not null,
    actor_type   text not null check (actor_type in ('user', 'api_key', 'system')),
    actor_id     uuid,
    actor_label  text not null,
    action       text not null,
    target       text,
    details      jsonb not null,
    prev_hash    bytea,
    hash         bytea not null
);
create index audit_events_chain_idx on audit_events (chain, id);
create index audit_events_workspace_idx on audit_events (workspace_id, id desc);

create function audit_events_reject_change() returns trigger language plpgsql as $$
begin
    raise exception 'audit_events is append-only (% rejected)', tg_op using errcode = 'insufficient_privilege';
end;
$$;
create trigger audit_events_no_row_change before update or delete on audit_events
    for each row execute function audit_events_reject_change();
create trigger audit_events_no_truncate before truncate on audit_events
    for each statement execute function audit_events_reject_change();

-- 5. row-level security. Without the transaction-local setting streamcore.workspace_id nothing is visible.
alter table clusters enable row level security;
alter table clusters force row level security;
create policy clusters_workspace on clusters
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);

alter table audit_events enable row level security;
alter table audit_events force row level security;
-- Rows of the 'global' chain (no workspace) are visible only while streamcore.global_audit is 'on', which only
-- the audit log itself sets, to read the chain head and to verify the chain.
create policy audit_events_select on audit_events for select
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid
           or (workspace_id is null and current_setting('streamcore.global_audit', true) = 'on'));
create policy audit_events_insert on audit_events for insert
    with check (workspace_id is null
                or workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);

-- 6. grants: exactly what the runtime role needs, table by table
grant select, insert, update (name) on workspaces to ${appRole};
grant select, insert, update (password_hash) on users to ${appRole};
grant select, insert, update (role), delete on memberships to ${appRole};
grant select, insert, update (used_at, used_by, revoked_at) on invites to ${appRole};
grant select, insert, update (last_used_at, revoked_at) on api_keys to ${appRole};
grant select, insert, update, delete on clusters to ${appRole};
grant select, insert on audit_events to ${appRole};
grant usage on sequence audit_events_id_seq to ${appRole};
grant select, insert, update, delete on spring_session, spring_session_attributes to ${appRole};
