-- Workspace guardrails (ADR-0026): a second approver for production replays and payload visibility by role.
alter table workspaces add column require_second_approver boolean not null default false;
alter table workspaces add column payload_min_role text not null default 'viewer'
    check (payload_min_role in ('viewer', 'operator', 'admin', 'owner'));
grant update (require_second_approver, payload_min_role) on workspaces to ${appRole};
