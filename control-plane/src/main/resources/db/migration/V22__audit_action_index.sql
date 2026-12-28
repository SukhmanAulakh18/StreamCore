-- The audit log's action filter is a prefix match: a range on the action within one workspace.
create index audit_events_action_idx on audit_events (workspace_id, action collate "C", id desc);
