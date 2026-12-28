-- The names of a replay's clusters, written when a cluster is deleted so that its replays stay readable.
alter table replay_jobs add column source_cluster_name text;
alter table replay_jobs add column target_cluster_name text;

grant update (source_cluster_name, target_cluster_name) on replay_jobs to ${appRole};
