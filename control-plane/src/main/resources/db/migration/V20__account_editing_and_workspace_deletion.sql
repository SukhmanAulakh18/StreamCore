-- Account editing: a user may change their display name and email. email_changed marks an address its owner picked
-- after the account was made, which SCIM therefore does not take as proof of who the account belongs to (threat T-33).
alter table users add column email_changed boolean not null default false;
grant update (display_name, email, email_changed) on users to ${appRole};

-- Workspace deletion (ADR-0033). The audit chain of a deleted workspace is kept, so audit rows may name a workspace
-- that no longer exists.
alter table audit_events drop constraint audit_events_workspace_id_fkey;
grant delete on workspaces to ${appRole};
