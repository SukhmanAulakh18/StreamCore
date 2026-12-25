# Backup stale

Alert `BackupStale`: the last [daily backup](backup-and-restore.md#daily-backup) failed, the last successful one is more than 26 hours old, or none ever succeeded.

## Symptom

`BackupStale` is firing in Prometheus. `backup.sh` records its outcome in `/opt/streamcore/state/backup.prom`, which node-exporter (observability profile) serves to Prometheus.

## Impact

The application keeps working. A restore would lose everything written since the last good backup, and that window grows until a backup succeeds.

## Checks

```bash
cat /opt/streamcore/state/backup.prom                        # Unix timestamps; date -d @<value> converts one
systemctl list-timers streamcore-backup.timer                # is the timer enabled, when did it last run?
systemctl status streamcore-backup.service
journalctl -u streamcore-backup.service -n 50 --no-pager     # the error the script printed
ls -l /opt/streamcore/backups                                # local copies
df -h /opt/streamcore                                        # disk space
docker compose ps postgres node-exporter                     # both must be running
```

## Fix

| Journal or check shows | Do |
|---|---|
| no `streamcore-backup.timer` listed | Install and enable it: [daily backup](backup-and-restore.md#daily-backup) |
| `no age recipient (public key)` | Put the public key in `/opt/streamcore/backup-recipient.txt` |
| `BACKUP_BUCKET and BACKUP_PREFIX are required`, or an `aws` error | Check `/opt/streamcore/deploy.env`, the bucket and the instance role |
| `pg_dump` errors, or postgres not running | `docker compose logs --tail 50 postgres` |
| `No space left on device` | Free space, or lower `STREAMCORE_BACKUP_KEEP` |
| `another backup is running` | Wait for it; if it hangs, `systemctl stop streamcore-backup.service` |

Then run a backup:

```bash
systemctl start streamcore-backup.service
```

## Verify

```bash
cat /opt/streamcore/state/backup.prom    # the success timestamp is now, and newer than any failure timestamp
curl -s 'http://127.0.0.1:9090/api/v1/query?query=ALERTS{alertname="BackupStale"}' -g    # empty result within a minute
```

## Limits

- The metric says the script finished, not that the archive restores. That is the [restore drill](backup-and-restore.md#restore-drill).
- No alert if the observability profile is off, or if node-exporter itself is not running. Nothing notifies anyone: no Alertmanager is configured.
- With `STREAMCORE_STATE_DIR` changed, set it both for the script (`/opt/streamcore/deploy.env`) and in the Compose `.env`.

## Not verified

The `systemctl` and `journalctl` steps and an S3 upload failure were not exercised: there was no systemd host or AWS account.
