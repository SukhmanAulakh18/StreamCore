# Audit chain

## Audit chain broken

Alert `AuditChainBroken`: a verification found a row whose hash or link does not match. It fires only after someone ran a verification. Impact: the audit log of that workspace can no longer be trusted from the reported row on. Treat it as a security incident until explained.

### Checks

Do not edit or delete any row. First keep evidence:

```bash
./backup.sh
docker compose logs --since 7d app postgres > /root/audit-incident.log
```

Find the row: run the verification (console Audit page, or `POST /api/v1/workspaces/{ws}/audit-events/verification` as an admin); `firstBrokenId` is the first bad row.

```bash
docker compose exec -T postgres psql -U streamcore -d streamcore -c \
  "select id, at, actor_label, action, target from audit_events where id between <firstBrokenId>-3 and <firstBrokenId>+3 order by id"
```

### Fix

There is no repair: the application cannot update audit rows (ADR-0018), so a change needed superuser or owner access to the database, or damage underneath it. Compare with an earlier backup [restored elsewhere](backup-and-restore.md#restore-drill) to see what changed; review who had host and database access; rotate the [database passwords](rotate-db-password.md); if tampering is confirmed, follow [compromise](keyring-lost-or-compromised.md#compromised) steps and build a new host.

### Verify

A verification on the restored, trusted database returns `"ok":true`.

### Not verified

The alert was not made to fire. `AuditTest` covers detection of a tampered row.
