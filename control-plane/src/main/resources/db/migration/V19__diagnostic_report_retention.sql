-- Retention of diagnostic reports: the runtime role may now delete them, still only inside one workspace (V8's policy).
-- Runs as the owner role.
grant delete on diagnostic_reports to ${appRole};
