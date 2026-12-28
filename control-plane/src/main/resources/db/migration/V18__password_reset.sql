-- One-time password reset links that an operator prints on the host (docs/auth/mfa.md#password-reset). Only the
-- SHA-256 of a token is stored. Runs as the owner role.
create table password_reset_tokens (
    token_hash bytea primary key,
    user_id    uuid not null references users (id) on delete cascade,
    expires_at timestamptz not null,
    used_at    timestamptz,
    created_at timestamptz not null default now()
);

grant select, insert, update (used_at), delete on password_reset_tokens to ${appRole};
