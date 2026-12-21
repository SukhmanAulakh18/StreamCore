-- Replay approval records the target cluster as it was when an admin approved the job: its sandbox flag and bootstrap
-- servers. The worker compares them with the cluster before it runs or resumes the job and fails the job when either
-- changed, so a sandbox approval cannot end up writing to a cluster that has since become production or been repointed.
-- Both stay null for jobs approved before this migration (the worker does not check those).
alter table replay_jobs add column approved_target_sandbox boolean;
alter table replay_jobs add column approved_target_bootstrap text;

grant update (approved_target_sandbox, approved_target_bootstrap) on replay_jobs to ${appRole};
