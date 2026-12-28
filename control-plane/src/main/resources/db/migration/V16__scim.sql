-- SCIM 2.0 provisioning (ADR-0029, M12.3). Runs as the owner role. ${appRole} is the runtime role.
-- Every table is under row-level security, keyed by the workspace the SCIM token belongs to.

-- Whether the provider called the identity's email verified at the last sign-in or link. Identities from before this
-- column count as unverified until their next sign-in.
alter table user_identities add column email_verified boolean not null default false;
grant update (email_verified) on user_identities to ${appRole};

-- One active token per workspace. Only the SHA-256 of a token is stored: tokens carry 256 random bits.
create table scim_tokens (
    id           uuid primary key default gen_random_uuid(),
    workspace_id uuid not null references workspaces (id) on delete cascade,
    token_prefix text not null,
    token_hash   bytea not null,
    created_by   uuid not null references users (id) on delete cascade,
    created_at   timestamptz not null,
    last_used_at timestamptz,
    revoked_at   timestamptz
);
create unique index scim_tokens_hash_idx on scim_tokens (token_hash);
create unique index scim_tokens_active_idx on scim_tokens (workspace_id) where revoked_at is null;

-- The identity provider's view of a user in one workspace. It never changes the account in "users".
create table scim_users (
    workspace_id   uuid not null references workspaces (id) on delete cascade,
    user_id        uuid not null references users (id) on delete cascade,
    user_name      text not null,
    external_id    text,
    email          text not null,
    given_name     text,
    family_name    text,
    formatted_name text,
    display_name   text,
    active         boolean not null,
    -- The role SCIM last set from a mapped group. A role that differs was set by hand.
    group_role     text,
    created_at     timestamptz not null default now(),
    updated_at     timestamptz not null default now(),
    primary key (workspace_id, user_id)
);
create unique index scim_users_name_idx on scim_users (workspace_id, lower(user_name));
create unique index scim_users_external_idx on scim_users (workspace_id, external_id) where external_id is not null;

create table scim_groups (
    id           uuid primary key default gen_random_uuid(),
    workspace_id uuid not null references workspaces (id) on delete cascade,
    display_name text not null,
    external_id  text,
    role         text check (role in ('viewer', 'operator', 'admin')),
    created_at   timestamptz not null default now(),
    updated_at   timestamptz not null default now(),
    unique (workspace_id, id)
);
create unique index scim_groups_name_idx on scim_groups (workspace_id, lower(display_name));

create table scim_group_members (
    workspace_id uuid not null,
    group_id     uuid not null,
    user_id      uuid not null,
    primary key (group_id, user_id),
    foreign key (workspace_id, group_id) references scim_groups (workspace_id, id) on delete cascade,
    foreign key (workspace_id, user_id) references scim_users (workspace_id, user_id) on delete cascade
);
create index scim_group_members_user_idx on scim_group_members (workspace_id, user_id);

alter table scim_tokens enable row level security;
alter table scim_tokens force row level security;
create policy scim_tokens_workspace on scim_tokens
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);
-- Authentication happens before the workspace is known: a transaction that holds a token's hash may read that one row.
create policy scim_tokens_by_hash on scim_tokens for select
    using (token_hash = decode(nullif(current_setting('streamcore.scim_token_hash', true), ''), 'hex'));

alter table scim_users enable row level security;
alter table scim_users force row level security;
create policy scim_users_workspace on scim_users
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);

alter table scim_groups enable row level security;
alter table scim_groups force row level security;
create policy scim_groups_workspace on scim_groups
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);

alter table scim_group_members enable row level security;
alter table scim_group_members force row level security;
create policy scim_group_members_workspace on scim_group_members
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);

grant select, insert on scim_tokens to ${appRole};
grant update (last_used_at, revoked_at) on scim_tokens to ${appRole};
grant select, insert, update, delete on scim_users, scim_groups, scim_group_members to ${appRole};
