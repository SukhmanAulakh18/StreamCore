-- Phase 11 (ADR-0027): the daily model token budget sums a workspace's reports since midnight UTC. Usage, latency and
-- estimated cost are stored in the existing model column, so no column is added.
create index diagnostic_reports_workspace_started_idx on diagnostic_reports (workspace_id, started_at);
