-- OIDC single sign-on (ADR-0029, M12.1). An account created by single sign-on has no password.
alter table users alter column password_hash drop not null;

-- Who a provider says a user is. Matched by (issuer, subject) only; the email is for display.
create table user_identities (
    id            uuid primary key default gen_random_uuid(),
    user_id       uuid not null references users (id) on delete cascade,
    provider_id   text not null,
    issuer        text not null,
    subject       text not null,
    email         text,
    created_at    timestamptz not null default now(),
    last_login_at timestamptz,
    unique (issuer, subject)
);
create index user_identities_user on user_identities (user_id);
grant select, insert, update (email, provider_id, last_login_at), delete on user_identities to ${appRole};

-- Single sign-on starts are counted per client address in their own bucket.
alter table login_attempts drop constraint login_attempts_kind_check;
alter table login_attempts add constraint login_attempts_kind_check
    check (kind in ('email', 'ip', 'register-ip', 'bearer-ip', 'sso-start-ip'));

alter table workspaces add column require_sso boolean not null default false;
grant update (require_sso) on workspaces to ${appRole};
