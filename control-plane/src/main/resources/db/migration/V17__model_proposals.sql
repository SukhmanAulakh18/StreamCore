-- M11.7 (ADR-0028): replays proposed by the diagnosis model and planned by a person. Runs as the owner role.
alter table workspaces add column model_proposals boolean not null default false;
grant update (model_proposals) on workspaces to ${appRole};

-- The diagnostic report whose proposal a person planned this replay from; null for any other replay. No foreign key:
-- a job outlives a deleted cluster and its reports as history. There is no update grant, so the label cannot be removed.
alter table replay_jobs add column proposal_report_id uuid;
