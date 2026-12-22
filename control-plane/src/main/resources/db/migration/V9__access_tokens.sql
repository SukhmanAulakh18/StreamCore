-- Phase 9: personal access tokens (ADR-0024). Runs as the owner role. ${appRole} is the runtime role.
-- Only the SHA-256 of a token is stored: tokens carry 256 random bits, so a fast hash is enough.
create table access_tokens (
    id           uuid primary key default gen_random_uuid(),
    user_id      uuid not null references users (id) on delete cascade,
    workspace_id uuid not null references workspaces (id) on delete cascade,
    name         text not null check (char_length(name) between 1 and 64),
    token_prefix text not null,
    token_hash   bytea not null,
    role         text not null check (role in ('viewer', 'operator', 'admin')),
    created_at   timestamptz not null,
    expires_at   timestamptz not null,
    last_used_at timestamptz,
    revoked_at   timestamptz
);
create unique index access_tokens_hash_idx on access_tokens (token_hash);
create index access_tokens_workspace_created_idx on access_tokens (workspace_id, created_at desc, id desc);
create index access_tokens_user_idx on access_tokens (workspace_id, user_id);

alter table access_tokens enable row level security;
alter table access_tokens force row level security;
create policy access_tokens_workspace on access_tokens
    using (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid)
    with check (workspace_id = nullif(current_setting('streamcore.workspace_id', true), '')::uuid);
-- Authentication happens before the workspace is known: a transaction that holds a token's hash may read that one row.
create policy access_tokens_by_hash on access_tokens for select
    using (token_hash = decode(nullif(current_setting('streamcore.token_hash', true), ''), 'hex'));

grant select, insert on access_tokens to ${appRole};
grant update (last_used_at, revoked_at) on access_tokens to ${appRole};

-- Actions taken with an access token are audited as such.
alter table audit_events drop constraint audit_events_actor_type_check;
alter table audit_events add constraint audit_events_actor_type_check
    check (actor_type in ('user', 'api_key', 'access_token', 'system'));
