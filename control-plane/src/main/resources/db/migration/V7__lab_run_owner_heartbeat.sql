-- Lab runs belong to one control-plane instance. The owner (a random id per process) refreshes heartbeat_at every few
-- seconds while it runs the run; recovery and cancel only act on runs whose owner is gone, i.e. whose heartbeat is stale.
-- Both stay null for rows written before this migration (treated as stale).
alter table lab_runs add column owner text;
alter table lab_runs add column heartbeat_at timestamptz;

grant update (owner, heartbeat_at) on lab_runs to ${appRole};
