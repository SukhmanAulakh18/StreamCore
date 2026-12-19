create table workspaces (
    id         text primary key,
    name       text not null,
    created_at timestamptz not null default now()
);

insert into workspaces (id, name) values ('local', 'Local');

create table clusters (
    id                uuid primary key,
    workspace_id      text not null references workspaces (id),
    name              text not null,
    bootstrap_servers text not null,
    security_protocol text not null check (security_protocol in ('PLAINTEXT')),
    created_at        timestamptz not null,
    updated_at        timestamptz not null,
    unique (workspace_id, name)
);

create index clusters_workspace_created_idx on clusters (workspace_id, created_at desc, id);
