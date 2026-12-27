# Audit chain

Each audit row carries `SHA-256(previous row's hash || canonical row)` in one chain per workspace and one `global` chain ([ADR-0018](../adr/0018-tenant-isolation-and-audit-log.md)). Two things check it:

- **The application**, when an admin asks (console Audit page, or `POST /api/v1/workspaces/{ws}/audit-events/verification`): one workspace.
- **`audit-anchor.sh`** on the host, nightly: every chain, including `global`. It also writes an **anchor** (per chain: head row id, head hash, row count) and compares the database with every earlier anchor. That catches what the chain alone cannot: history rewritten with all later hashes recomputed, and newest rows removed.

An anchor proves something only if whoever changes the database cannot change the anchor. On AWS they go to an S3 bucket with Object Lock in COMPLIANCE mode ([Terraform](../../deploy/terraform/aws/README.md#audit-anchor-bucket)). **With `STREAMCORE_ANCHOR_UPLOAD=none` they stay on the host and do not protect against a host compromise.** Even with S3, an attacker who controls the host can stop or replace the script; the anchors already locked stay, and can be compared from another machine. Rows added and altered between two runs are not covered by any anchor.

## Nightly check

Needs `python3` and the `aws` CLI (both on Amazon Linux 2023).

```bash
cp systemd/streamcore-audit-anchor.{service,timer} /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now streamcore-audit-anchor.timer
systemctl start streamcore-audit-anchor.service && journalctl -u streamcore-audit-anchor.service -n 20   # first run, now
```

Settings are listed at the top of [`audit-anchor.sh`](../../deploy/production/audit-anchor.sh); put them in `/opt/streamcore/deploy.env`. A host that Terraform created before the anchor bucket existed needs `ANCHOR_BUCKET=<terraform output anchor_bucket>` added there by hand: the user data runs on first boot only. Without AWS, set `STREAMCORE_ANCHOR_UPLOAD=none`.

The first run is the baseline: it can only say that the chains are consistent now. A run downloads all anchors still in the bucket, one per day of retention.

## Audit chain broken

Alert `AuditChainBroken`: a verification in the application found a bad row in the last hour, or the last nightly check failed. Impact: unless the journal shows an operational error, the audit log can no longer be trusted. **Treat it as a security incident until explained.**

### Checks

```bash
journalctl -u streamcore-audit-anchor.service -n 50 --no-pager
cat /opt/streamcore/state/audit_anchor.prom
```

| Journal shows | Meaning |
|---|---|
| `chain verification failed, first bad row id N` | row N does not match its hash or its link to the row before |
| `history differs from anchor F at row id N` | rows up to N were changed, added or removed after anchor F, even if the chain is consistent |
| `row id N, the head in anchor F, is gone` | rows were removed from the end of the chain (or the database was restored from before F) |
| `anchors F and G disagree` | someone wrote an anchor that contradicts another |
| no `AUDIT CHECK FAILED` line | the check could not run (Postgres down, S3 or IAM error, settings). Fix that and run it again |

Do not edit or delete any row, and do not "fix" the chain: recomputing hashes destroys the evidence. First keep evidence:

```bash
./backup.sh
docker compose logs --since 7d app postgres > /root/audit-incident.log
cp -a /opt/streamcore/anchors /root/audit-incident-anchors
```

Find the first bad row. `chain verification failed` names it. For an anchor mismatch, the id is an anchored head, so the change is at or before it: compare with a backup made before the change, restored into a **separate** database (below). Around a given id:

```bash
docker compose exec -T postgres psql -U streamcore -d streamcore -c \
  "select id, at, chain, actor_label, action, target from audit_events where id between <id>-3 and <id>+3 order by id"
```

### Fix

There is no repair: the application cannot update audit rows (ADR-0018), so a change needed superuser or owner access to the database, or damage underneath it. Restore an earlier backup [somewhere else](backup-and-restore.md#restore-drill) and compare the two, for example by saving on each side the output of

```bash
docker compose exec -T postgres psql -U streamcore -d streamcore -Atc \
  "select chain, id, at, actor_label, action, target, details, encode(hash, 'hex') from audit_events order by chain, id"
```

and running `diff`. Review who had host and database access, rotate the [database passwords](rotate-db-password.md), and if tampering is confirmed follow the [compromise](keyring-lost-or-compromised.md#compromised) steps and build a new host. Check the anchors in S3 from a trusted machine, including older object versions (`aws s3api list-object-versions`): the host can add a new version under an existing name, not remove the old one.

After a deliberate restore or a recorded incident the old anchors no longer match the database, and they cannot be deleted before their retention ends. Keep them, and start a new baseline under a new prefix: set `ANCHOR_PREFIX` in `deploy.env` (on AWS also `local.anchor_prefix` in Terraform, which limits what the host may write). Locally, move the old files out of `/opt/streamcore/anchors`.

### Verify

`systemctl start streamcore-audit-anchor.service` succeeds, and a verification on the trusted database returns `"ok":true`.

### Not verified

No alert was made to fire. `AuditTest` covers the application's detection; `scripts/audit-anchor-check.sh` covers the script's, with local anchors and a stand-in for the `aws` CLI. The `systemctl` steps, a real S3 upload and Object Lock were not exercised.

## Audit anchor stale

Alert `AuditAnchorStale`: no successful nightly check for more than 26 hours, or none ever.

```bash
systemctl list-timers streamcore-audit-anchor.timer       # installed and enabled?
journalctl -u streamcore-audit-anchor.service -n 50 --no-pager
```

Install the timer ([nightly check](#nightly-check)) or fix what the journal shows; if the run failed with `AUDIT CHECK FAILED`, follow [audit chain broken](#audit-chain-broken). Then `systemctl start streamcore-audit-anchor.service`; `audit_anchor.prom` then shows a success timestamp of now.
