-- Login rate limiter state, shared by all control-plane instances. Runs as the owner role; ${appRole} is the runtime role.
-- Written before anyone is authenticated, so it has no workspace and is deliberately outside row-level security.
-- A key (email or client address) is stored only as its SHA-256.
create table login_attempts (
    kind            text not null check (kind in ('email', 'ip', 'register-ip', 'bearer-ip')),
    key_hash        bytea not null,
    failures        int not null default 0,
    last_failure_at timestamptz,
    blocked_until   timestamptz,
    in_flight       int not null default 0,
    reserved_at     timestamptz,
    updated_at      timestamptz not null,
    primary key (kind, key_hash)
);
create index login_attempts_updated_idx on login_attempts (updated_at);

grant select, insert, update, delete on login_attempts to ${appRole};
