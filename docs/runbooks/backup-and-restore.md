# Back up and restore

Leads here: setting up backups, a failed `streamcore-backup.service`, lost or damaged data, or a restore drill.

What is in a backup: the whole PostgreSQL database (accounts, sessions, clusters with **encrypted** credentials, audit log, jobs). What is not: the keyring ([backed up separately](#keyring-backup)), the database password files, `.env`, Caddy's certificates and Prometheus data. A backup without its keyring cannot decrypt cluster credentials; that is intended.

The host holds only the age **public** key, so it cannot decrypt its own backups. The private key is offline, with the operator. Lose it and every backup is unreadable.

## Daily backup

```bash
cp systemd/streamcore-backup.{service,timer} /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now streamcore-backup.timer
systemctl start streamcore-backup.service && journalctl -u streamcore-backup.service -n 20   # first run, now
```

The unit expects the repository at `/opt/streamcore/app`. `backup.sh` keeps the newest 7 local copies (`STREAMCORE_BACKUP_KEEP`) in `/opt/streamcore/backups` and uploads each to `s3://$BACKUP_BUCKET/$BACKUP_PREFIX/` from the host; the bucket expires objects (Terraform `backup_retention_days`). Its settings are listed at the top of the script; put overrides in `/opt/streamcore/deploy.env`. If you use `backup_kms_key_arn`, set `STREAMCORE_BACKUP_SSE=bucket`.

## When a backup fails

With the observability profile the [`BackupStale` alert](backup-stale.md) shows it (in Prometheus only, nobody is notified); without it, look for it.

```bash
systemctl list-timers streamcore-backup.timer
journalctl -u streamcore-backup.service --since -2d
df -h /opt/streamcore
aws s3 ls "s3://$(. /opt/streamcore/deploy.env; echo "$BACKUP_BUCKET/$BACKUP_PREFIX")"
```

Common causes: no public key file, Postgres not running, a full disk, the instance role or bucket changed. Fix, then `systemctl start streamcore-backup.service`.

## Restore

Restoring replaces the database. The keyring on the host must contain the key ids in use when the backup was made (put the saved keyring into `/opt/streamcore/secrets/keyring` first, owner `10001:10001`, mode 0600).

```bash
# 1. Bring the private key to the host for this run only, in memory:
umask 077; cat > /run/backup.key            # paste, then Ctrl-D
# 2. Restore. FILE is a local copy or s3://bucket/prefix/name
./restore.sh --identity /run/backup.key FILE            # empty database (new host)
./restore.sh --identity /run/backup.key --force FILE    # replace an existing database
shred -u /run/backup.key
# 3. Start and check
docker compose up -d --wait
```

The script decrypts and authenticates the whole file before touching anything, stops Caddy and the app, refuses a non-empty database without `--force`, and restores in one transaction. If Session Manager logging is on, what you paste may be recorded: then decrypt on your own machine instead and restore the plain dump with `pg_restore`, deleting it afterwards.

## Verify

- Sign in; the clusters are listed; "test connection" succeeds (proves the keyring matches).
- Verify the audit chain (workspace admin): console Audit page, or `POST /api/v1/workspaces/{ws}/audit-events/verification` returns `"ok":true`.

## Restore drill

Do one after installing and then regularly: restore the latest backup onto a scratch host or your machine (any directory with this repository, its own secrets directory, the saved keyring, `STREAMCORE_DOMAIN=localhost STREAMCORE_TLS_MODE=internal`) and run the checks above. The automated `RestoreDrillTest` covers dump, restore, migrations, row counts, audit chain and keyring on every build, but not your files.

## Keyring backup

```bash
./backup-keyring.sh                                            # prints the options
./backup-keyring.sh --recipient-file /root/keyring-recipient.txt --output /root/keyring.age
```

Use a different age key than for database backups and keep the copy in a different place (not the backup bucket). Nothing is uploaded. Repeat after every [rotation](rotate-keyring.md).

## Not verified

Locally exercised: backup with `STREAMCORE_BACKUP_UPLOAD=none`, retention, refusal of a private key as recipient, restore into a fresh volume, refusal of a non-empty database and of a wrong key, `--force`, keyring backup. Not exercised: the S3 upload and download, the instance role, the systemd units on a host (checked with `systemd-analyze verify` only).
