-- Passkeys as a second factor (ADR-0037). Identity tables like user_totp: not under row-level security.
create table webauthn_credentials (
    id            uuid primary key,
    user_id       uuid not null references users (id) on delete cascade,
    credential_id bytea not null unique,
    -- The public key as COSE (CBOR).
    public_key    bytea not null,
    sign_count    bigint not null,
    name          text not null,
    created_at    timestamptz not null,
    last_used_at  timestamptz
);
create index webauthn_credentials_user on webauthn_credentials (user_id);

-- A single-use challenge: one per user for a registration, one per pending login for a sign-in.
create table webauthn_challenges (
    id                 uuid primary key,
    user_id            uuid not null references users (id) on delete cascade,
    login_challenge_id uuid references login_challenges (id) on delete cascade,
    purpose            text not null check (purpose in ('register', 'login')),
    challenge          bytea not null,
    expires_at         timestamptz not null,
    unique nulls not distinct (user_id, purpose, login_challenge_id)
);
create index webauthn_challenges_login on webauthn_challenges (login_challenge_id);

grant select, insert, update, delete on webauthn_credentials, webauthn_challenges to ${appRole};
