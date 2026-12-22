# Control plane down

## Control plane down

Alert `ControlPlaneDown`: Prometheus could not scrape `app:9091` for 2 minutes. Also come here for a 502 from Caddy. Impact: the console and API are unavailable; replays and lab runs stop. Kafka is not affected.

### Checks

```bash
docker compose ps
docker compose logs --tail 100 app            # JSON; look for the last "ERROR" and "Refusing to start"
docker inspect "$(docker compose ps -q app)" --format '{{.State.Status}} exit={{.State.ExitCode}} oom={{.State.OOMKilled}} restarts={{.RestartCount}}'
docker compose ps postgres && docker compose logs --tail 30 postgres
df -h / && free -m
```

### Fix

| Finding | Action |
|---|---|
| `Refusing to start with the production profile` | The message names each setting: [production guard](../deploy/production.md#the-production-guard) |
| `which is not in the keyring` | [Keyring lost or compromised](keyring-lost-or-compromised.md) |
| `password authentication failed` | [Rotate the database password](rotate-db-password.md#if-it-fails) |
| `Cannot read the file named by ..._FILE` or permission denied | Owner and mode of the secret files: [secrets layout](../deploy/production.md#secrets) |
| Out of memory | Stop the observability profile, or use a larger instance type |
| Disk full | `docker image prune`, remove old local backups; enlarge the volume |
| Postgres unhealthy | Fix it first; if the data is damaged, [restore](backup-and-restore.md#restore) |

Then `docker compose up -d --wait`.

### Verify

`curl -s https://your.domain/health/ready` answers `UP` and the Prometheus target is up again.

### Not verified

The alert was not made to fire.
