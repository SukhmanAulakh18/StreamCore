-- TOTP second factor (ADR-0029, M12.2). Identity tables like users: not under row-level security.
-- Each envelope (ADR-0017) holds the TOTP secret and the key that the user's recovery codes are HMACed with.
create table user_totp (
    user_id            uuid primary key references users (id) on delete cascade,
    secret_ciphertext  bytea,
    secret_key_id      text,
    pending_ciphertext bytea,
    pending_key_id     text,
    -- The newest time step a code was accepted for: a code is used once.
    last_step          bigint not null default 0,
    confirmed_at       timestamptz
);

create table totp_recovery_codes (
    user_id   uuid not null references users (id) on delete cascade,
    code_hash bytea not null,
    primary key (user_id, code_hash)
);

-- A password login waiting for its second factor.
create table login_challenges (
    id         uuid primary key,
    user_id    uuid not null references users (id) on delete cascade,
    expires_at timestamptz not null,
    attempts   int not null default 0
);
create index login_challenges_expiry on login_challenges (expires_at);

grant select, insert, update, delete on user_totp, totp_recovery_codes, login_challenges to ${appRole};

alter table workspaces add column require_mfa boolean not null default false;
grant update (require_mfa) on workspaces to ${appRole};
